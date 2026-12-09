package io.libp2p.protocol.waggle

import io.libp2p.core.Connection
import io.libp2p.core.PeerId
import java.time.Duration

/**
 * Marks the Waggle API, which follows a working draft of the spec (libp2p/specs#732) and will
 * change with it, without deprecation. It does not cover the generated protobuf classes in
 * `io.libp2p.protocol.waggle.pb`, which cannot be annotated and are not part of the supported API.
 *
 * The suppression is for Kotlin 1.6, where RequiresOptIn itself is experimental without
 * `-opt-in=kotlin.RequiresOptIn`. Opt-in is enforced either way. Java callers do not see it.
 */
@Suppress("OPT_IN_IS_NOT_ENABLED")
@RequiresOptIn(message = "Waggle follows a draft spec and its API will change without notice", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS)
annotation class ExperimentalWaggleApi

/** Receives every message of a subscribed topic. Called on the Waggle event thread: hand expensive work off. */
@ExperimentalWaggleApi
fun interface WaggleTopicHandler {
    /** [metadata] and [pieces] are null when the field is absent, which is distinct from empty. */
    fun onMessage(peer: PeerId, connection: Connection, objectId: ByteArray, metadata: ByteArray?, pieces: ByteArray?)
}

/** All callbacks run on the Waggle event thread. Hand expensive work off. */
@ExperimentalWaggleApi
interface WaggleEventListener {
    /** The remote subscribed to [topic] on [connection]: we can now send it messages. */
    fun onSubscribed(peer: PeerId, connection: Connection, topic: ByteArray) {}

    /** The remote closed its subscription to [topic] on [connection]. */
    fun onUnsubscribed(peer: PeerId, connection: Connection, topic: ByteArray) {}

    /**
     * Our subscription stream for [topic] is gone:
     * - it could not be opened ([cause] is set). A peer that does not speak Waggle
     *   ([io.libp2p.core.NoSuchRemoteProtocolException]) is never retried; other failures are,
     * - the remote closed it ([cause] is null), or
     * - we closed it because the connection's inbound queue was full ([cause] is an [InboundQueueFullException]).
     * @param willRetry the stream will be reopened after a backoff. False once out of attempts, or
     * when the executor refused the reopen timer.
     */
    fun onStreamFailed(peer: PeerId, connection: Connection, topic: ByteArray, cause: Throwable?, willRetry: Boolean) {}
}

@ExperimentalWaggleApi
data class WaggleConfig(
    /** Maximum size of one protobuf frame, not counting its length prefix. */
    val maxFrameSize: Int = 65536,
    /** Messages handed to a connection and not yet written, across all its topics. */
    val maxQueuedMessagesPerConnection: Int = 5000,
    /** Bytes handed to a connection and not yet written, across all its topics. */
    val maxQueuedBytesPerConnection: Long = 4L * 1024 * 1024,
    /**
     * Calls (`send`, `subscribe`, `unsubscribe`, `subscribers`) that the event thread has not taken
     * up yet, across all peers. Over this, a call fails at once with [QueueFullException]. Bounds
     * what an application calling faster than the event thread drains can make us hold, before the
     * per-connection budget applies to a send.
     */
    val maxPendingSends: Int = 10_000,
    /** Bytes of the calls counted by [maxPendingSends]: their topic, plus a send's message. */
    val maxPendingSendBytes: Long = 64L * 1024 * 1024,
    /**
     * Messages read from a connection and not yet handled by their [WaggleTopicHandler]. One more
     * and we close the subscription stream it came on, drop it, and reopen the stream after a backoff.
     */
    val maxInboundMessagesPerConnection: Int = 5000,
    /** Bytes of the messages counted by [maxInboundMessagesPerConnection]. */
    val maxInboundBytesPerConnection: Long = 16L * 1024 * 1024,
    /**
     * Handshakes read and waiting for the event thread to admit them, across all connections. One
     * more and its stream is closed at once. Bounds what a remote can queue behind a slow topic
     * handler by reconnecting, which the per-connection stream cap does not.
     */
    val maxPendingHandshakes: Int = 1000,
    /** Inbound subscription streams per connection, counted from stream open. */
    val maxInboundStreamsPerConnection: Int = 50,
    val maxTopicIdSize: Int = 1024,
    /** An inbound stream that has not sent its TopicSubscription after this long is closed. 1 ms to a day. */
    val handshakeTimeout: Duration = Duration.ofSeconds(5),
    /** Delay before the first attempt to reopen a subscription stream the remote closed; doubles per attempt. At least 1 ms. */
    val reopenInitialBackoff: Duration = Duration.ofSeconds(1),
    /** At most a day. */
    val reopenMaxBackoff: Duration = Duration.ofSeconds(60),
    /** Consecutive reopen attempts without receiving anything before giving up on a stream. */
    val maxReopenAttempts: Int = 5,
    /** Inbound subscriptions to topics this rejects are closed; a filter that throws rejects. Called on the event thread. */
    val topicFilter: (ByteArray) -> Boolean = { true }
) {
    init {
        require(maxFrameSize > 0) { "maxFrameSize must be positive" }
        require(maxQueuedMessagesPerConnection > 0) { "maxQueuedMessagesPerConnection must be positive" }
        // A smaller budget would refuse every frame between the two sizes, for good.
        require(maxQueuedBytesPerConnection >= maxFrameSize) { "maxQueuedBytesPerConnection must be at least maxFrameSize" }
        require(maxPendingSends > 0) { "maxPendingSends must be positive" }
        require(maxPendingSendBytes >= maxFrameSize) { "maxPendingSendBytes must be at least maxFrameSize" }
        require(maxInboundMessagesPerConnection > 0) { "maxInboundMessagesPerConnection must be positive" }
        // A smaller budget would overflow on every frame between the two sizes, and the stream would
        // be given up on after maxReopenAttempts.
        require(maxInboundBytesPerConnection >= maxFrameSize) { "maxInboundBytesPerConnection must be at least maxFrameSize" }
        require(maxPendingHandshakes > 0) { "maxPendingHandshakes must be positive" }
        require(maxInboundStreamsPerConnection > 0) { "maxInboundStreamsPerConnection must be positive" }
        require(maxTopicIdSize > 0) { "maxTopicIdSize must be positive" }
        // Whole milliseconds: both are used as such, and less than one would round to no delay at all.
        require(handshakeTimeout >= MIN_DURATION && handshakeTimeout <= MAX_DURATION) { "handshakeTimeout must be between 1 ms and a day" }
        require(reopenInitialBackoff >= MIN_DURATION) { "reopenInitialBackoff must be at least 1 ms" }
        require(reopenMaxBackoff >= reopenInitialBackoff && reopenMaxBackoff <= MAX_DURATION) {
            "reopenMaxBackoff must be at least reopenInitialBackoff and at most a day"
        }
        require(maxReopenAttempts >= 0) { "maxReopenAttempts must not be negative" }
    }

    private companion object {
        /** Upper bound of the durations: keeps the backoff maths and Duration.toMillis far from overflowing. */
        val MAX_DURATION: Duration = Duration.ofDays(1)
        val MIN_DURATION: Duration = Duration.ofMillis(1)
    }
}

/** The peer holds no subscription to the topic with us. */
@ExperimentalWaggleApi
class PeerNotSubscribedException : RuntimeException("the peer is not subscribed to the topic")

/** The connection's inbound queue is full: we closed the subscription stream the next message came on. */
@ExperimentalWaggleApi
class InboundQueueFullException : RuntimeException("the connection's inbound queue is full")

/** The connection's outbound queue is full; the message was not queued. */
@ExperimentalWaggleApi
class QueueFullException : RuntimeException("the connection's outbound queue is full")
