package io.libp2p.pubsub.waggle

import io.libp2p.core.Connection
import io.libp2p.core.PeerId
import java.time.Duration

/** Receives every message of a subscribed topic. Called on the Waggle event thread: hand expensive work off. */
fun interface WaggleTopicHandler {
    /** [metadata] and [pieces] are null when the field is absent, which is distinct from empty. */
    fun onMessage(peer: PeerId, connection: Connection, objectId: ByteArray, metadata: ByteArray?, pieces: ByteArray?)
}

/** All callbacks run on the Waggle event thread. Hand expensive work off. */
interface WaggleEventListener {
    /** The remote subscribed to [topic] on [connection]: we can now send it messages. */
    fun onSubscribed(peer: PeerId, connection: Connection, topic: ByteArray) {}

    /** The remote closed its subscription to [topic] on [connection]. */
    fun onUnsubscribed(peer: PeerId, connection: Connection, topic: ByteArray) {}

    /**
     * Our subscription stream for [topic] could not be opened ([cause] is set; typically the peer
     * does not speak Waggle; never retried) or was closed by the remote ([cause] is null).
     * @param willRetry the stream will be reopened after a backoff
     */
    fun onStreamFailed(peer: PeerId, connection: Connection, topic: ByteArray, cause: Throwable?, willRetry: Boolean) {}
}

data class WaggleConfig(
    /** Maximum size of one protobuf frame, not counting its length prefix. */
    val maxFrameSize: Int = 65536,
    /** Messages handed to a connection and not yet written, across all its topics. */
    val maxQueuedMessagesPerConnection: Int = 5000,
    /** Bytes handed to a connection and not yet written, across all its topics. */
    val maxQueuedBytesPerConnection: Long = 4L * 1024 * 1024,
    /** Inbound subscription streams per connection, counted from stream open. */
    val maxInboundStreamsPerConnection: Int = 50,
    val maxTopicIdSize: Int = 1024,
    /** An inbound stream that has not sent its TopicSubscription after this long is closed. */
    val handshakeTimeout: Duration = Duration.ofSeconds(5),
    /** Delay before the first attempt to reopen a subscription stream the remote closed; doubles per attempt. */
    val reopenInitialBackoff: Duration = Duration.ofSeconds(1),
    val reopenMaxBackoff: Duration = Duration.ofSeconds(60),
    /** Consecutive reopen attempts without receiving anything before giving up on a stream. */
    val maxReopenAttempts: Int = 5,
    /** Inbound subscriptions to topics this rejects are closed. Called on the event thread. */
    val topicFilter: (ByteArray) -> Boolean = { true }
)

/** The peer holds no subscription to the topic with us. */
class PeerNotSubscribedException : RuntimeException("the peer is not subscribed to the topic")

/** The connection's outbound queue is full; the message was not queued. */
class QueueFullException : RuntimeException("the connection's outbound queue is full")
