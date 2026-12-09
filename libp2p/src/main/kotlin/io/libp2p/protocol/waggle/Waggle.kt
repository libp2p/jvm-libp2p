package io.libp2p.protocol.waggle

import com.google.protobuf.ByteString
import com.google.protobuf.CodedOutputStream
import io.libp2p.core.Connection
import io.libp2p.core.ConnectionHandler
import io.libp2p.core.NoSuchRemoteProtocolException
import io.libp2p.core.P2PChannel
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.multistream.ProtocolDescriptor
import io.libp2p.etc.types.WBytes
import io.libp2p.etc.types.hasCauseOfType
import io.libp2p.etc.util.netty.mux.RemoteWriteClosed
import io.libp2p.etc.util.netty.protobuf.LimitedProtobufVarint32FrameDecoder
import io.libp2p.protocol.waggle.pb.WaggleRpc.ObjectPieces
import io.libp2p.protocol.waggle.pb.WaggleRpc.TopicSubscription
import io.netty.channel.Channel
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.codec.protobuf.ProtobufDecoder
import io.netty.handler.codec.protobuf.ProtobufEncoder
import io.netty.handler.codec.protobuf.ProtobufVarint32LengthFieldPrepender
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@ExperimentalWaggleApi
const val WAGGLE_PROTOCOL_ID = "/waggle/1.0"

// Field numbers in waggle.proto: TopicSubscription's, then ObjectPieces'.
private const val TOPIC_ID_FIELD = 1
private const val OBJECT_ID_FIELD = 2
private const val PIECES_METADATA_FIELD = 3
private const val PIECES_FIELD = 4

/**
 * Transport for the Waggle pubsub protocol (libp2p/specs#732, r1 draft).
 *
 * Experimental: the spec is a working draft and this API will change with it. Kotlin callers have
 * to opt in with [ExperimentalWaggleApi]; Java callers get no such check. The protobuf classes
 * generated in `io.libp2p.protocol.waggle.pb` are public, as protoc makes them, and carry no
 * opt-in; they are wire format, not part of the supported API. Nothing here is active
 * unless an application creates an instance and registers it on a Host with `protocols { +waggle }`.
 *
 * This is the wire only. Waggle never interprets object ids, metadata or pieces, and this class
 * neither caches nor forwards anything: what to send to whom is the application's decision, made
 * with [send] and a [WaggleTopicHandler].
 *
 * Stream model: to subscribe we open a stream, write one [TopicSubscription] and then only read
 * [ObjectPieces]. The remote does the same towards us, and that inbound stream is the one we
 * write the topic's [ObjectPieces] to. Closing a stream unsubscribes. We never write to, nor
 * half-close, a stream we opened after the handshake: implementations take either as an
 * unsubscribe.
 *
 * We subscribe on one connection per peer (the primary; another takes over when it closes) and
 * accept subscriptions on any connection.
 *
 * Outbound flow control: a message counts against its connection's budget (messages and bytes)
 * from the moment it is handed to the stream until its write completes; over budget, sends fail
 * fast. When a write completes depends on the transport, and so does what the budget bounds:
 * - QUIC: once QUIC has taken the data into the stream's flow-control window. A peer that reads
 *   slowly holds writes back, so the budget bounds memory. A peer that stops reading without
 *   closing the stream holds them back for good: the writes neither complete nor fail, nothing
 *   closes the stream, and the budget stays taken, so every later send on that connection, on
 *   any topic, fails with [QueueFullException] until the stream or the connection closes.
 * - Mplex: as soon as the frame is queued on the connection. Mplex does not bound that queue, so
 *   the budget bounds nothing: what a slow peer does not read piles up on the connection.
 * - Yamux: as soon as the frame is sent within the stream's window or held in Yamux's send
 *   buffer. That buffer is bounded per connection (10 MiB by default, summed across all streams).
 *   A write that overflows it gets the stream doing that write reset, whichever stream that is:
 *   it may be another protocol's, such as gossipsub's. The connection stays open.
 *
 * Inbound flow control: messages read from a connection and not yet handled count against its
 * inbound budget. Over budget, the subscription stream the next message came on is closed and
 * reopened after a backoff (see [WaggleConfig.maxInboundMessagesPerConnection]).
 *
 * Handlers and listeners must not block the event thread. Besides delaying Waggle, a stalled one
 * lets work queue up behind it: every connection the Host makes queues one task there, even one
 * that never speaks Waggle, which the Host's connection rate and limits bound, not Waggle.
 *
 * State lives on a single event thread, and handlers and listeners are called on it, except for
 * what has to be bounded before the event thread sees it. These are atomic or concurrent and also
 * touched from Netty threads or the caller's: the per-connection outbound (queued) and inbound
 * message counters, the open inbound stream counts, the pending handshake count, the streams
 * awaiting their handshake, the pending-send counters, and the futures of calls still waiting for
 * the event thread.
 */
@ExperimentalWaggleApi
class Waggle private constructor(
    private val config: WaggleConfig,
    /** Internal for tests only, and hidden from Java. */
    @get:JvmSynthetic
    internal val executor: ScheduledExecutorService,
    /** True when we created [executor], and so shut it down on [close]. */
    private val ownsExecutor: Boolean
) : ProtocolBinding<Unit>, ConnectionHandler, AutoCloseable {

    /** Runs on its own event thread, which [close] shuts down. */
    @JvmOverloads
    constructor(config: WaggleConfig = WaggleConfig()) : this(config, defaultExecutor(), true)

    /**
     * Runs on [executor], which has to be single threaded, and must run every task it accepts and
     * not refuse any while this instance is open, as an unbounded single-thread executor like the
     * default one does. A refusal is logged and leaves Waggle's view of connections stale: a
     * dropped connection-close notification, say, keeps a closed connection as its peer's primary,
     * so a reconnect does not reopen our subscriptions. [close] leaves it running. Waggle
     * cancels its timers on [close] and when a connection goes away; unless [executor] removes
     * cancelled tasks from its queue (`ScheduledThreadPoolExecutor.removeOnCancelPolicy`), a
     * cancelled reopen timer keeps the state it refers to reachable until it would have fired, up
     * to `reopenMaxBackoff`. (Handshake timeouts run on the streams' Netty event loops instead.)
     */
    constructor(config: WaggleConfig, executor: ScheduledExecutorService) : this(config, executor, false)

    private val logger = LoggerFactory.getLogger(Waggle::class.java)

    override val protocolDescriptor = ProtocolDescriptor(WAGGLE_PROTOCOL_ID)

    private val listeners = CopyOnWriteArrayList<WaggleEventListener>()

    /** Tests only, and hidden from Java. */
    @get:JvmSynthetic
    internal val testHooks = WaggleTestHooks()

    private class PeerState(val peerId: PeerId) {
        val connections = ArrayList<ConnState>()

        /** The connection our own subscription streams are on. */
        var primary: ConnState? = null

        /** The stream each topic's messages last went to, by topic. */
        private val chosen = HashMap<WBytes, Pair<ConnState, SendStreamHandler>>()

        fun chosenCount() = chosen.size

        /** Forgets [handler] as [topic]'s stream, if it is: it has closed. */
        fun forgetSendStream(topic: WBytes, handler: SendStreamHandler) {
            if (chosen[topic]?.second === handler) chosen.remove(topic)
        }

        /** Forgets every stream chosen on [cs]: it has closed. */
        fun forgetSendStreams(cs: ConnState) {
            chosen.values.removeIf { it.first === cs }
        }

        fun forgetAllSendStreams() = chosen.clear()

        /**
         * The stream to write [topic]'s messages to. Sticky: the one chosen before, for as long as
         * the remote stays subscribed on it, since a stream on another connection could overtake
         * writes still outstanding on it. Once it is gone, the primary connection's if the remote
         * subscribed there, or else any.
         */
        fun sendStream(topic: WBytes): Pair<ConnState, SendStreamHandler>? {
            chosen[topic]?.also { (cs, handler) -> if (cs.sendStreams[topic] === handler && usable(cs, handler)) return cs to handler }
            chosen.remove(topic)
            val cs = primary?.takeIf { usable(it, topic) } ?: connections.firstOrNull { usable(it, topic) } ?: return null
            return (cs to cs.sendStreams.getValue(topic)).also { chosen[topic] = it }
        }

        private fun usable(cs: ConnState, topic: WBytes) = cs.sendStreams[topic]?.let { usable(cs, it) } ?: false

        /**
         * Still in [ConnState.sendStreams] is not enough: Netty may have finished closing the stream,
         * or its connection, before the event thread has run the callback that removes it.
         */
        private fun usable(cs: ConnState, handler: SendStreamHandler) =
            !handler.stream.closeFuture().isDone && !cs.connection.closeFuture().isDone
    }

    private class ConnState(val connection: Connection, val peer: PeerState) {
        /** Streams the remote opened, by topic: we write ObjectPieces to them. */
        val sendStreams = HashMap<WBytes, SendStreamHandler>()

        /** Streams we opened, by topic: we read ObjectPieces from them. Only on the peer's primary connection. */
        val recvStreams = HashMap<WBytes, Stream>()

        /** Streams we are opening, by topic. */
        val opening = HashMap<WBytes, PendingOpen>()
        val reopenAttempts = HashMap<WBytes, Int>()

        /** Pending reopens of streams in [recvStreams], by topic. */
        val reopenTimers = HashMap<WBytes, ScheduledFuture<*>>()

        /**
         * Cancels this connection's reopen timers, the only timers it has on Waggle's executor.
         * (Handshake timeouts are per-stream Netty timers, cancelled in SendStreamHandler.handlerRemoved.)
         * With an executor that removes cancelled tasks (removeOnCancelPolicy, as the default one
         * does) they then no longer keep it reachable; other executors hold on to a cancelled task
         * until it would have fired.
         */
        fun cancelTimers() {
            reopenTimers.values.forEach { it.cancel(false) }
            reopenTimers.clear()
        }

        /** Messages, and bytes, handed to this connection's streams and not yet written. Released from Netty threads too. */
        val queuedMessages = AtomicInteger()
        val queuedBytes = AtomicLong()

        /** Messages read from this connection and not yet handled. Also touched from Netty threads. */
        val inboundMessages = AtomicInteger()
        val inboundBytes = AtomicLong()
    }

    /** A subscription stream being opened, which unsubscribe and close can still cancel. */
    private class PendingOpen {
        /** Set and read on the event thread only. */
        var cancelled = false

        /** Completes when the muxer has created the stream, before negotiation. */
        var stream: CompletableFuture<out Stream>? = null

        fun cancel() {
            cancelled = true
            stream?.thenAccept { it.close() }
        }
    }

    /** Set once by [close]; from then on event thread tasks are dropped and API calls fail. */
    private val closed = AtomicBoolean(false)

    /** Completed once the close cleanup has run. Never handed out: [closeAsync] returns dependent copies. */
    private val cleanupDone = CompletableFuture<Unit>()

    /** API calls whose task has not started, each as the action that fails it; see [submit]. */
    private val pendingCalls: MutableSet<() -> Unit> = ConcurrentHashMap.newKeySet()

    /**
     * Open inbound streams per connection, counted on the streams' Netty threads, so the cap does
     * not depend on the event thread being free. An entry goes when its connection closes.
     */
    private val inboundStreamCounts = ConcurrentHashMap<Connection, AtomicInteger>()

    /** Messages, and their bytes, passed to [send] that the event thread has not taken up yet. */
    private val pendingSends = AtomicInteger()
    private val pendingSendBytes = AtomicLong()

    /** Handshakes read and waiting for the event thread, across all connections. */
    private val pendingHandshakes = AtomicInteger()

    /** Inbound streams that have not sent their TopicSubscription yet. Touched from Netty threads. */
    private val handshaking: MutableSet<Stream> = ConcurrentHashMap.newKeySet()

    // Everything below is confined to the event thread.
    private val subscribedTopics = HashMap<WBytes, WaggleTopicHandler>()
    private val connections = HashMap<Connection, ConnState>()
    private val peers = HashMap<PeerId, PeerState>()

    /** Fails with [IllegalStateException] once this instance is closed. */
    fun addListener(listener: WaggleEventListener) {
        check(!closed.get()) { "Waggle is closed" }
        listeners += listener
        // A close racing with this may have cleared the list already: take it out again.
        if (closed.get()) {
            listeners -= listener
            throw IllegalStateException("Waggle is closed")
        }
    }

    fun removeListener(listener: WaggleEventListener) {
        listeners -= listener
    }

    // ---- Public API ---------------------------------------------------------------------------

    /*
     * subscribe, unsubscribe, subscribers and send check the topic on the calling thread, and fail
     * with IllegalArgumentException when it is longer than maxTopicIdSize or its TopicSubscription
     * would not fit maxFrameSize: a peer configured like us would refuse it. Each call then counts
     * against maxPendingSends and maxPendingSendBytes (its topic, plus a send's message) until the
     * event thread takes it up, and fails with QueueFullException over either.
     */

    /**
     * Opens a subscription stream for [topic] to every current and future peer. Every message a
     * peer sends on it goes to [handler]. Fails if the topic is already subscribed.
     */
    fun subscribe(topic: ByteArray, handler: WaggleTopicHandler): CompletableFuture<Unit> =
        submitForTopic(topic) { t -> subscribe(t, handler) }

    private fun subscribe(t: WBytes, handler: WaggleTopicHandler) {
        check(t !in subscribedTopics) { "already subscribed to this topic" }
        subscribedTopics[t] = handler
        peers.values.forEach { peer -> peer.primary?.also { openRecvStream(it, t) } }
    }

    /**
     * Closes our subscription streams for [topic]. A stream still being opened is cancelled, but its
     * request stays with the muxer until it settles: subscribing and unsubscribing one topic in
     * quick succession can queue several, bounded by how fast the application calls.
     */
    fun unsubscribe(topic: ByteArray): CompletableFuture<Unit> = submitForTopic(topic) { t ->
        if (subscribedTopics.remove(t) != null) {
            connections.values.forEach { cs ->
                cs.opening.remove(t)?.cancel()
                cs.recvStreams.remove(t)?.close()
                cs.reopenTimers.remove(t)?.cancel(false)
                // A later subscribe starts afresh, even for a topic we had given up on.
                cs.reopenAttempts.remove(t)
            }
        }
    }

    /**
     * Sends one message to [peer] on [topic]. The peer has to be subscribed to the topic with us;
     * we do not. Messages to one peer on one topic arrive in the order they were sent as long as
     * they go over the same stream, which they keep to for as long as it stays open. Once it, or
     * its connection, goes away, later messages take another stream and may overtake those still
     * in flight on the old one: the draft has no sequencing to restore the order.
     *
     * Completes when the message has been written to the stream. Fails, without queueing
     * anything, with [PeerNotSubscribedException], [QueueFullException] (over `maxPendingSends`
     * or over the connection's budget), [IllegalArgumentException] when the message exceeds
     * `maxFrameSize` or the topic is too long, or [IllegalStateException] once this instance is
     * closed. The sizes and the pending-send bound are checked before this returns, on the
     * calling thread.
     *
     * All arrays, [peer]'s included, are copied before this returns, so the caller may reuse them.
     */
    fun send(
        topic: ByteArray,
        peer: PeerId,
        objectId: ByteArray,
        metadata: ByteArray?,
        pieces: ByteArray?
    ): CompletableFuture<Unit> {
        if (closed.get()) return failedFuture(IllegalStateException("Waggle is closed"))
        // Sizes and pending bound first, on the calling thread, before we copy and hold anything.
        topicError(topic)?.also { return failedFuture(it) }
        val size = waggleFrameSize(objectId.size, metadata?.size, pieces?.size)
        if (size > config.maxFrameSize) {
            return failedFuture(IllegalArgumentException("frame of $size bytes exceeds maxFrameSize ${config.maxFrameSize}"))
        }
        // The topic is copied and held too, so it counts.
        val reserved = size + topic.size
        if (!reservePendingSend(reserved)) return failedFuture(QueueFullException())
        // Built here, not on the event thread: ByteString.copyFrom copies, and the caller may reuse
        // its buffers once we return. Up to the submit below, a throw must release the reservation.
        val t: WBytes
        val to: PeerId
        val msg: ObjectPieces
        try {
            testHooks.beforeSendBuild?.invoke()
            t = WBytes(topic.copyOf())
            // A PeerId compares the array it was built over, which the caller may reuse.
            to = PeerId(peer.bytes.copyOf())
            val builder = ObjectPieces.newBuilder().setObjectID(ByteString.copyFrom(objectId))
            metadata?.also { builder.piecesMetadata = ByteString.copyFrom(it) }
            pieces?.also { builder.pieces = ByteString.copyFrom(it) }
            msg = builder.build()
        } catch (e: Throwable) {
            releasePendingSend(reserved)
            throw e
        }
        val written = CompletableFuture<Unit>()
        submit(release = { releasePendingSend(reserved) }) {
            val (cs, sendStream) = peers[to]?.sendStream(t) ?: throw PeerNotSubscribedException()
            // Only the event thread adds, so checking first and adding after cannot overshoot.
            if (cs.queuedMessages.get() >= config.maxQueuedMessagesPerConnection ||
                cs.queuedBytes.get() + size > config.maxQueuedBytesPerConnection
            ) {
                throw QueueFullException()
            }
            // The budget is released by the write's own future, which completes in every case,
            // including a stream that closed before our cleanup removed it from sendStreams.
            val future = sendStream.write(msg)
            cs.queuedMessages.incrementAndGet()
            cs.queuedBytes.addAndGet(size)
            val settled = AtomicBoolean(false)
            val settle = { result: io.netty.util.concurrent.Future<*> ->
                // Exactly once, from the listener or from the check below. The counters are atomic.
                if (settled.compareAndSet(false, true)) {
                    cs.queuedMessages.decrementAndGet()
                    cs.queuedBytes.addAndGet(-size)
                    if (result.isSuccess) {
                        written.complete(Unit)
                    } else {
                        written.completeExceptionally(result.cause())
                        // A stream that cannot be written to is no subscription any more. Note that a
                        // QUIC peer that merely stops reading never gets here: its writes stay pending
                        // in flow control, neither completing nor failing (see the class KDoc).
                        sendStream.stream.close()
                    }
                }
            }
            future.addListener { settle(it) }
            // Netty notifies the listener on the channel's event loop, and one that is shutting
            // down may drop the notification: the write it refused has failed already, so settle
            // it here. A write it accepted still runs, and notifies, before the loop ends.
            if (future.isDone && sendStream.eventLoopShuttingDown()) settle(future)
        }.whenComplete { _, error ->
            // Once the task has run, the write's own future settles this, even if we close.
            if (error != null) written.completeExceptionally(error)
        }
        return written
    }

    private fun reservePendingSend(size: Long): Boolean {
        val messages = pendingSends.incrementAndGet()
        val bytes = pendingSendBytes.addAndGet(size)
        if (messages > config.maxPendingSends || bytes > config.maxPendingSendBytes) {
            releasePendingSend(size)
            return false
        }
        return true
    }

    private fun releasePendingSend(size: Long) {
        pendingSends.decrementAndGet()
        pendingSendBytes.addAndGet(-size)
    }

    private fun <T> failedFuture(e: Throwable) = CompletableFuture<T>().also { it.completeExceptionally(e) }

    /**
     * A future of its own for each caller, so that cancelling it leaves the original alone. Not
     * CompletableFuture.copy(): Android has that only from API 31.
     */
    private fun <T> CompletableFuture<T>.dependentCopy(): CompletableFuture<T> = thenApply { it }

    /**
     * A PeerId the application may change: one compares the array it was built over, and ours are
     * the keys peers are routed by.
     */
    private fun PeerId.detached() = PeerId(bytes.copyOf())

    /** Why [topic] cannot be used, or null. */
    private fun topicError(topic: ByteArray): Throwable? = when {
        topic.size > config.maxTopicIdSize ->
            IllegalArgumentException("topic of ${topic.size} bytes exceeds maxTopicIdSize ${config.maxTopicIdSize}")
        CodedOutputStream.computeByteArraySize(TOPIC_ID_FIELD, topic) > config.maxFrameSize ->
            IllegalArgumentException("a TopicSubscription for a topic of ${topic.size} bytes exceeds maxFrameSize ${config.maxFrameSize}")
        else -> null
    }

    /**
     * Runs [block] with a copy of [topic] on the event thread, once [topic] passed [topicError] and
     * the call got a pending slot, which it holds until the event thread takes it up.
     */
    private fun <T> submitForTopic(topic: ByteArray, block: (WBytes) -> T): CompletableFuture<T> {
        if (closed.get()) return failedFuture(IllegalStateException("Waggle is closed"))
        topicError(topic)?.also { return failedFuture(it) }
        val reserved = topic.size.toLong()
        if (!reservePendingSend(reserved)) return failedFuture(QueueFullException())
        val t = try {
            // Copied here, not on the event thread: the caller may reuse its buffer once we return.
            WBytes(topic.copyOf())
        } catch (e: Throwable) {
            releasePendingSend(reserved)
            throw e
        }
        return submit(release = { releasePendingSend(reserved) }) { block(t) }
    }

    /** Tests only, and hidden from Java: how many streams are chosen for sending, across peers. */
    @JvmSynthetic
    internal fun chosenSendStreams(): CompletableFuture<Int> = submit { peers.values.sumOf { it.chosenCount() } }

    /** Peers that currently hold a subscription to [topic] with us. */
    fun subscribers(topic: ByteArray): CompletableFuture<Set<PeerId>> = submitForTopic(topic) { t ->
        peers.values.filter { it.sendStream(t) != null }.map { it.peerId.detached() }.toSet()
    }

    /**
     * Closes every Waggle stream and drops all state. Idempotent: every call returns its own future,
     * all completing together, so cancelling one leaves the others alone.
     *
     * At once: API calls fail with [IllegalStateException] from then on. The future completes once
     * the event thread has released all state and started closing the streams, which close
     * asynchronously; calls still waiting for the event thread then fail with
     * [IllegalStateException], right after it. A call already running completes as it would have. If the executor refuses
     * that work, as one the application has already shut down does, it runs on the calling thread
     * instead, and the future is complete when this returns.
     *
     * Shuts down the event thread if this instance created it, never an executor the application
     * passed in. Do not shut that one down while this future is pending: with `shutdownNow` the
     * cleanup may never run, and a cleanup the executor refuses runs on the calling thread, where
     * it can race a Waggle task the executor is still running.
     *
     * The instance stays registered on its Host, if it was: inbound Waggle streams are then closed
     * as they arrive.
     */
    fun closeAsync(): CompletableFuture<Unit> {
        if (!closed.compareAndSet(false, true)) return cleanupDone.dependentCopy()
        // From here no listener is called or kept; the cleanup clears the list again.
        listeners.clear()
        try {
            executor.execute { releaseAll() }
        } catch (e: RejectedExecutionException) {
            // No event thread will run it. Its tasks still draining, if any, are dropped since
            // closed is set, and do not touch the state.
            logger.debug("Waggle event thread refused the cleanup, running it here", e)
            releaseAll()
        }
        return cleanupDone.dependentCopy()
    }

    /** Same as [closeAsync], without waiting for it. */
    override fun close() {
        closeAsync()
    }

    private fun releaseAll() {
        try {
            releaseState()
        } finally {
            // Here, as the cleanup's last step, not in closeAsync once the cleanup is queued: on
            // Android, shutdown with our policies cancels queued tasks even when due, and so would
            // cancel the cleanup itself when close is called from the event thread.
            if (ownsExecutor) executor.shutdown()
        }
    }

    private fun releaseState() {
        guarded {
            connections.values.forEach { cs ->
                cs.cancelTimers()
                cs.opening.values.forEach { it.cancel() }
                cs.recvStreams.values.forEach { it.close() }
                cs.sendStreams.values.forEach { it.stream.close() }
                // The connection may stay up for other protocols, and its close callback, which
                // holds this state, skips its cleanup once we are closed.
                cs.opening.clear()
                cs.recvStreams.clear()
                cs.sendStreams.clear()
                cs.reopenAttempts.clear()
                cs.peer.forgetAllSendStreams()
                cs.peer.connections.clear()
                cs.peer.primary = null
            }
            listeners.clear()
            handshaking.forEach { it.close() }
            handshaking.clear()
            inboundStreamCounts.clear()
            connections.clear()
            peers.clear()
            subscribedTopics.clear()
        }
        // Complete first: a call's continuation may wait for the close.
        cleanupDone.complete(Unit)
        // Then the calls whose task has not started, as it might never run: an application may
        // shut its executor down once the close is complete.
        pendingCalls.forEach { it() }
        pendingCalls.clear()
    }

    // ---- libp2p wiring ------------------------------------------------------------------------

    override fun handleConnection(conn: Connection) {
        // Never throws: the Host calls every protocol's handler in turn, and a throw here would
        // fail the connection for all of them.
        onEventThread { connState(conn) }
    }

    /** Responder side: the remote opened a stream to subscribe to one of our topics. */
    override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out Unit> {
        val stream = ch as Stream
        if (stream.isInitiator || closed.get()) {
            // Our own streams are created through SubscribeBinding, never through this binding.
            stream.close()
            return CompletableFuture.completedFuture(Unit)
        }
        // Counted from stream open, here on the stream's Netty thread rather than on the event
        // thread, which a slow topic handler may hold: a stream over the cap is closed before it
        // gets a pipeline or any queued work.
        val count = inboundStreamCounter(stream.connection)
        if (count.incrementAndGet() > config.maxInboundStreamsPerConnection) {
            count.decrementAndGet()
            logger.debug("Too many inbound Waggle streams from {}", stream.remotePeerId())
            stream.close()
            return CompletableFuture.completedFuture(Unit)
        }
        // The slot is held by the stream and, once it has sent its handshake, by the handshake's task
        // on the event thread too: it is free again only when both are gone, so a remote cannot
        // pile up queued handshakes by closing streams while the event thread is busy.
        val slot = InboundSlot(count)
        handshaking += stream
        stream.closeFuture().thenRun {
            slot.release()
            handshaking -= stream
        }
        // close() may have run its cleanup since the check above, and so missed this stream.
        if (closed.get()) {
            stream.close()
            inboundStreamCounts.remove(stream.connection, count)
            return CompletableFuture.completedFuture(Unit)
        }
        stream.pushHandler(LimitedProtobufVarint32FrameDecoder(config.maxFrameSize))
        stream.pushHandler(ProtobufVarint32LengthFieldPrepender())
        stream.pushHandler(ProtobufDecoder(TopicSubscription.getDefaultInstance()))
        stream.pushHandler(ProtobufEncoder())
        stream.pushHandler(SendStreamHandler(stream, slot))
        return CompletableFuture.completedFuture(Unit)
    }

    /** One slot under maxInboundStreamsPerConnection, held by any number of holders. */
    private class InboundSlot(private val count: AtomicInteger) {
        private val holders = AtomicInteger(1)

        fun retain() {
            holders.incrementAndGet()
        }

        fun release() {
            if (holders.decrementAndGet() == 0) count.decrementAndGet()
        }
    }

    /** The open inbound stream count of [conn], created on first use and dropped when [conn] closes. */
    private fun inboundStreamCounter(conn: Connection): AtomicInteger {
        inboundStreamCounts[conn]?.also { return it }
        val created = AtomicInteger()
        return inboundStreamCounts.putIfAbsent(conn, created)
            // Registered outside putIfAbsent: on a closed connection it runs at once.
            ?: created.also { conn.closeFuture().thenRun { inboundStreamCounts.remove(conn, created) } }
    }

    /** Initiator side: one binding instance per stream, because the topic is a per-stream parameter. */
    private inner class SubscribeBinding(
        private val cs: ConnState,
        private val topic: WBytes
    ) : ProtocolBinding<RecvStreamHandler> {
        override val protocolDescriptor = ProtocolDescriptor(WAGGLE_PROTOCOL_ID)

        override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out RecvStreamHandler> {
            val stream = ch as Stream
            stream.pushHandler(LimitedProtobufVarint32FrameDecoder(config.maxFrameSize))
            stream.pushHandler(ProtobufVarint32LengthFieldPrepender())
            stream.pushHandler(ProtobufDecoder(ObjectPieces.getDefaultInstance()))
            stream.pushHandler(ProtobufEncoder())
            val handler = RecvStreamHandler(stream, cs, topic)
            stream.pushHandler(handler)
            return CompletableFuture.completedFuture(handler)
        }
    }

    /** Handler on a stream the remote opened. Reads the handshake, then the stream is write-only. */
    private inner class SendStreamHandler(val stream: Stream, private val slot: InboundSlot) : ChannelInboundHandlerAdapter() {
        private var subscribed = false
        private lateinit var channel: Channel

        /** On the stream's Netty thread, so it fires even while the event thread is held. */
        private var handshakeTimeout: io.netty.util.concurrent.ScheduledFuture<*>? = null

        override fun handlerAdded(ctx: ChannelHandlerContext) {
            channel = ctx.channel()
            handshakeTimeout = try {
                ctx.executor().schedule(
                    {
                        if (!subscribed) {
                            logger.debug("No Waggle handshake from {} in time", stream.remotePeerId())
                            stream.close()
                        }
                    },
                    config.handshakeTimeout.toMillis(),
                    TimeUnit.MILLISECONDS
                ).also { timer -> testHooks.handshakeTimeoutScheduled?.invoke(timer) }
            } catch (e: RejectedExecutionException) {
                // No deadline, no stream: it would otherwise hold its slot for good.
                logger.debug("Could not schedule the Waggle handshake timeout, closing the stream", e)
                stream.close()
                null
            }
        }

        override fun handlerRemoved(ctx: ChannelHandlerContext) {
            handshakeTimeout?.cancel(false)
        }

        /**
         * Writes [message] through the whole pipeline. Unlike [Stream.writeAndFlush] this returns the
         * write's future, which completes even when the stream is already closed and its handlers gone.
         */
        fun write(message: ObjectPieces): ChannelFuture = channel.writeAndFlush(message)

        fun eventLoopShuttingDown() = channel.eventLoop().isShuttingDown

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            if (subscribed || msg !is TopicSubscription) {
                logger.debug("Unexpected message on a Waggle subscription stream from {}", stream.remotePeerId())
                stream.close()
                return
            }
            subscribed = true
            handshakeTimeout?.cancel(false)
            // Stays in handshaking until admitted or rejected, so that the close cleanup closes it if
            // its admission task never runs.
            // Checked before copying the topic.
            if (msg.topicID.size() > config.maxTopicIdSize) {
                logger.debug("Too long a Waggle topic id from {}", stream.remotePeerId())
                stream.close()
                return
            }
            // Across all connections: a remote reconnecting gets a fresh stream cap per connection,
            // but not more room here.
            if (pendingHandshakes.incrementAndGet() > config.maxPendingHandshakes) {
                pendingHandshakes.decrementAndGet()
                logger.debug("Too many Waggle handshakes waiting, closing the stream from {}", stream.remotePeerId())
                stream.close()
                return
            }
            val topic = WBytes(msg.topicID.toByteArray())
            // The task holds the stream's slot, and its place among the pending handshakes, until it
            // has run, or been dropped.
            slot.retain()
            val release = {
                pendingHandshakes.decrementAndGet()
                slot.release()
            }
            onEventThread(
                ifClosed = {
                    release()
                    stream.close()
                }
            ) {
                try {
                    remoteSubscribed(this, topic)
                } finally {
                    handshaking -= stream
                    release()
                }
            }
        }

        override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
            // The subscriber never writes after the handshake, so a write-close is an unsubscribe.
            if (evt is RemoteWriteClosed) stream.close()
            super.userEventTriggered(ctx, evt)
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            logger.debug("Error on Waggle send stream", cause)
            stream.close()
        }
    }

    /**
     * Handler on a stream we opened. The event thread writes the handshake once it has made the
     * stream its current one for the topic; everything read after that is an ObjectPieces for it.
     */
    private inner class RecvStreamHandler(
        val stream: Stream,
        private val cs: ConnState,
        private val topic: WBytes
    ) : ChannelInboundHandlerAdapter() {
        private var overflowed = false
        private lateinit var channel: Channel

        override fun handlerAdded(ctx: ChannelHandlerContext) {
            channel = ctx.channel()
        }

        /**
         * Writes our TopicSubscription. Called from the event thread, so the write runs as a task on
         * the stream's Netty thread, after the negotiation handlers that would add their own length
         * prefix have left the pipeline: they leave in the task that completed the negotiation.
         */
        fun writeHandshake(): ChannelFuture =
            channel.writeAndFlush(TopicSubscription.newBuilder().setTopicID(ByteString.copyFrom(topic.array)).build())

        /**
         * Hands [msg] to the event thread, within the connection's inbound budget. Mux streams ignore
         * autoRead (the muxer pushes every frame into the stream as it arrives), so we cannot pause
         * reading. Over budget we drop the message and close the stream right here, which stops the
         * remote at once; the event thread reopens the stream later.
         */
        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            msg as ObjectPieces
            if (overflowed) return
            val size = msg.serializedSize.toLong()
            if (cs.inboundMessages.get() >= config.maxInboundMessagesPerConnection ||
                cs.inboundBytes.get() + size > config.maxInboundBytesPerConnection
            ) {
                overflowed = true
                logger.debug("Waggle inbound queue full for {}, closing the stream", cs.peer.peerId)
                // Queued before the close, so it runs before recvStreamClosed would.
                onEventThread { recvStreamOverflowed(cs, topic, stream) }
                stream.close()
                return
            }
            cs.inboundMessages.incrementAndGet()
            cs.inboundBytes.addAndGet(size)
            val release: () -> Unit = {
                cs.inboundMessages.decrementAndGet()
                cs.inboundBytes.addAndGet(-size)
            }
            // Released whether the task runs, is dropped once we are closed, or is refused.
            onEventThread(ifClosed = release) {
                try {
                    handleReceived(cs, topic, stream, msg)
                } finally {
                    release()
                }
            }
            testHooks.frameQueued?.invoke()
        }

        override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
            // The remote will send nothing more, so the subscription is over. We never write on
            // this stream ourselves, and so would otherwise keep it half-open for good.
            if (evt is RemoteWriteClosed) stream.close()
            super.userEventTriggered(ctx, evt)
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            logger.debug("Error on Waggle receive stream", cause)
            stream.close()
        }
    }

    // ---- Event thread -------------------------------------------------------------------------

    /** The state of [conn], created on first use. Null if the connection is already closed. */
    private fun connState(conn: Connection): ConnState? {
        connections[conn]?.also { return it }
        if (conn.closeFuture().isDone) return null
        val peer = peers.getOrPut(conn.secureSession().remoteId) { PeerState(conn.secureSession().remoteId) }
        val cs = ConnState(conn, peer)
        connections[conn] = cs
        peer.connections += cs
        conn.closeFuture().thenRun { onEventThread { connectionClosed(cs) } }
        if (peer.primary == null) makePrimary(cs)
        return cs
    }

    private fun makePrimary(cs: ConnState) {
        cs.peer.primary = cs
        subscribedTopics.keys.forEach { openRecvStream(cs, it) }
    }

    private fun connectionClosed(cs: ConnState) {
        val peer = cs.peer
        connections.remove(cs.connection)
        cs.cancelTimers()
        peer.forgetSendStreams(cs)
        peer.connections -= cs
        if (peer.connections.isEmpty()) {
            peers.remove(peer.peerId)
        } else if (peer.primary === cs) {
            // Move our subscriptions to a connection that is still alive.
            makePrimary(peer.connections.first())
        }
    }

    /** True while [cs] is where our subscription to [topic] belongs. */
    private fun wantsRecvStream(cs: ConnState, topic: WBytes) =
        topic in subscribedTopics && connections[cs.connection] === cs && cs.peer.primary === cs

    private fun openRecvStream(cs: ConnState, topic: WBytes) {
        if (topic in cs.recvStreams || topic in cs.opening) return
        val pending = PendingOpen()
        cs.opening[topic] = pending
        val promise = try {
            cs.connection.muxerSession().createStream(SubscribeBinding(cs, topic))
        } catch (e: Exception) {
            // A muxer that refuses outright, as a shut-down one may: the same as a failed open, for
            // this connection only, and the caller carries on with the others.
            cs.opening.remove(topic, pending)
            recvStreamOpenFailed(cs, topic, e)
            return
        }
        pending.stream = promise.stream
        testHooks.afterStreamRequested?.invoke()
        promise.controller
            .whenComplete { handler, error ->
                onEventThread(ifClosed = { handler?.stream?.close() }) {
                    if (cs.opening[topic] === pending) cs.opening.remove(topic)
                    val stream = handler?.stream
                    when {
                        pending.cancelled -> stream?.close()
                        error != null -> recvStreamOpenFailed(cs, topic, error)
                        !wantsRecvStream(cs, topic) || topic in cs.recvStreams -> stream?.close()
                        else -> keepRecvStream(cs, topic, handler)
                    }
                }
            }
    }

    /**
     * Makes [handler]'s stream the current one for [topic], then writes our handshake on it. In
     * that order, all on the event thread: the peer only sends once it has our handshake, so its
     * first message cannot be dropped as coming from a stream that is not current yet, and a stream
     * unsubscribed or closed before this point never writes a handshake at all.
     *
     * Once written, a handshake cannot be called back: an unsubscribe right after closes the
     * stream behind it, and the peer sees a subscription that ends at once.
     */
    private fun keepRecvStream(cs: ConnState, topic: WBytes, handler: RecvStreamHandler) {
        val stream = handler.stream
        cs.recvStreams[topic] = stream
        stream.closeFuture().thenRun { onEventThread { recvStreamClosed(cs, topic, stream) } }
        testHooks.handshakeWritten?.invoke()
        handler.writeHandshake().addListener { written ->
            // The peer never got our subscription: close, and the stream goes through the usual reopen.
            if (!written.isSuccess) {
                logger.debug("Could not write the Waggle handshake, closing the stream", written.cause())
                stream.close()
            }
        }
    }

    /**
     * A peer that does not speak Waggle (multistream answered that the protocol is not supported)
     * is reported once and never retried. Any other failure, such as no stream credit for now or a
     * stream reset during negotiation, is retried like a stream the remote closed.
     */
    private fun recvStreamOpenFailed(cs: ConnState, topic: WBytes, error: Throwable) {
        // A closed connection: the usual path when the connection goes. Its close is handled
        // before the failure of its streams, so this returns and nothing is reported, as for every
        // other stream of a gone connection.
        if (connections[cs.connection] !== cs) return
        // Only a failure handled in the window before that close is, such as a reset queued just
        // ahead of it, sees the closeFuture done here: final, so as not to promise a retry. The
        // connection's state decides, not the exception: a stream reset during negotiation fails
        // with the same ConnectionClosedException as a closing connection, and is worth a retry.
        if (error.hasCauseOfType(NoSuchRemoteProtocolException::class) || cs.connection.closeFuture().isDone) {
            notifyStreamFailed(cs, topic, error, false)
        } else if (wantsRecvStream(cs, topic)) {
            reopenRecvStream(cs, topic, error)
        }
    }

    /**
     * The remote closed a stream we still want. Reopen it after a backoff that doubles with every
     * consecutive attempt; receiving anything on the stream resets the count. A remote that keeps
     * rejecting the subscription is given up on after `maxReopenAttempts`.
     */
    private fun recvStreamClosed(cs: ConnState, topic: WBytes, stream: Stream) {
        if (cs.recvStreams[topic] !== stream) return // we closed it ourselves
        cs.recvStreams.remove(topic)
        if (wantsRecvStream(cs, topic)) reopenRecvStream(cs, topic, null)
    }

    /** We closed [stream] because the connection's inbound queue was full. Reopened like a remote close. */
    private fun recvStreamOverflowed(cs: ConnState, topic: WBytes, stream: Stream) {
        if (cs.recvStreams[topic] !== stream) return
        cs.recvStreams.remove(topic)
        if (wantsRecvStream(cs, topic)) reopenRecvStream(cs, topic, InboundQueueFullException())
    }

    private fun reopenRecvStream(cs: ConnState, topic: WBytes, cause: Throwable?) {
        val attempts = cs.reopenAttempts[topic] ?: 0
        // Null when out of attempts, or when the executor refuses the timer: either way no retry.
        val timer = if (attempts < config.maxReopenAttempts) {
            schedule(reopenDelay(attempts)) {
                cs.reopenTimers.remove(topic)
                if (wantsRecvStream(cs, topic)) openRecvStream(cs, topic)
            }
        } else {
            null
        }
        if (timer != null) {
            cs.reopenAttempts[topic] = attempts + 1
            cs.reopenTimers.put(topic, timer)?.cancel(false)
        }
        // Last, so that nothing a listener does can skip our own bookkeeping.
        notifyStreamFailed(cs, topic, cause, timer != null)
    }

    /**
     * reopenInitialBackoff doubled [attempts] times, capped at reopenMaxBackoff. Saturating: both
     * are at most a day (see [WaggleConfig]), and we stop doubling once at the cap.
     */
    private fun reopenDelay(attempts: Int): Duration {
        val maxMillis = config.reopenMaxBackoff.toMillis()
        var millis = config.reopenInitialBackoff.toMillis()
        repeat(attempts) {
            if (millis >= maxMillis) return Duration.ofMillis(maxMillis)
            millis = if (millis > maxMillis / 2) maxMillis else millis * 2
        }
        return Duration.ofMillis(millis.coerceAtMost(maxMillis))
    }

    private fun notifyStreamFailed(cs: ConnState, topic: WBytes, cause: Throwable?, willRetry: Boolean) {
        notifyListeners { it.onStreamFailed(cs.peer.peerId.detached(), cs.connection, topic.array.copyOf(), cause, willRetry) }
    }

    /**
     * Calls every listener, each on its own: one that throws, even an Error such as the one TODO()
     * throws, neither stops the others nor our own work.
     */
    private fun notifyListeners(call: (WaggleEventListener) -> Unit) {
        listeners.forEach { listener ->
            try {
                call(listener)
            } catch (e: Throwable) {
                rethrowIfFatal(e)
                logger.warn("Waggle event listener failed", e)
            }
        }
    }

    private fun remoteSubscribed(handler: SendStreamHandler, topic: WBytes) {
        val stream = handler.stream
        val cs = connState(stream.connection)
        // Every path but acceptance closes the stream, which also frees its slot under
        // maxInboundStreamsPerConnection. A stream that has already closed (its handshake was read
        // first) is no subscription; a close still in progress is caught by the closeFuture
        // listener below, as an unsubscribe. Streams over the cap never get this far, and the
        // handshake timeout cannot fire once the handshake is read: both happen on the stream's
        // Netty thread.
        if (cs == null ||
            stream.closeFuture().isDone ||
            topic in cs.sendStreams ||
            !topicAllowed(topic)
        ) {
            logger.debug("Rejecting Waggle subscription from {}", stream.remotePeerId())
            stream.close()
            return
        }
        val peer = cs.peer
        cs.sendStreams[topic] = handler
        stream.closeFuture().thenRun {
            onEventThread {
                cs.peer.forgetSendStream(topic, handler)
                if (cs.sendStreams[topic] === handler) {
                    cs.sendStreams.remove(topic)
                    notifyListeners { it.onUnsubscribed(peer.peerId.detached(), cs.connection, topic.array.copyOf()) }
                }
            }
        }
        notifyListeners { it.onSubscribed(peer.peerId.detached(), cs.connection, topic.array.copyOf()) }
    }

    /** [WaggleConfig.topicFilter], with a filter that throws taken as a rejection. */
    private fun topicAllowed(topic: WBytes): Boolean = try {
        config.topicFilter(topic.array.copyOf())
    } catch (e: Throwable) {
        rethrowIfFatal(e)
        logger.warn("Waggle topic filter failed, rejecting the subscription", e)
        false
    }

    private fun handleReceived(cs: ConnState, topic: WBytes, stream: Stream, msg: ObjectPieces) {
        // Only from the topic's current stream: after an unsubscribe and a new subscribe, a frame
        // still queued from the old stream belongs to neither.
        if (connections[cs.connection] !== cs || cs.recvStreams[topic] !== stream) return
        val handler = subscribedTopics[topic] ?: return
        cs.reopenAttempts.remove(topic)
        handler.onMessage(
            cs.peer.peerId.detached(),
            cs.connection,
            msg.objectID.toByteArray(),
            if (msg.hasPiecesMetadata()) msg.piecesMetadata.toByteArray() else null,
            if (msg.hasPieces()) msg.pieces.toByteArray() else null
        )
    }

    /**
     * Runs [block] on the event thread. The future completes with its result, or with the exception
     * it threw, unwrapped.
     *
     * The call is claimed exactly once, which runs [release]: by its task as it starts while we are
     * open, before running [block], or else by the executor's refusal or [closeAsync]'s cleanup,
     * which fail it. A task that starts once we are closed leaves it to the cleanup, which
     * completes the close future first. So a running call is never failed under it, its pending
     * slot is free before anything sees its result, and a continuation waiting for the close
     * never waits for itself.
     */
    private fun <T> submit(release: () -> Unit = {}, block: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        val claimed = AtomicBoolean(false)
        val claim = { claimed.compareAndSet(false, true).also { if (it) release() } }
        val fail = { if (claim()) result.completeExceptionally(IllegalStateException("Waggle is closed")) }
        // Added before checking closed: closeAsync sets closed before its cleanup fails what it
        // finds, so one of us fails it.
        pendingCalls += fail
        if (closed.get()) {
            pendingCalls -= fail
            fail()
            return result
        }
        try {
            executor.execute {
                if (!closed.get() && claim()) {
                    pendingCalls -= fail
                    try {
                        result.complete(block())
                    } catch (e: Throwable) {
                        result.completeExceptionally(e)
                        rethrowIfFatal(e)
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            pendingCalls -= fail
            if (claim()) result.completeExceptionally(if (closed.get()) IllegalStateException("Waggle is closed") else e)
        }
        return result
    }

    /**
     * Runs [block] on the event thread. A failure is logged, never silently dropped. Never throws:
     * this is called from Netty and from the Host's connection setup. Once we are closed, or when
     * the executor refuses the task, [ifClosed] runs instead, on the calling thread or the event thread.
     */
    private fun onEventThread(ifClosed: () -> Unit = {}, block: () -> Unit) {
        try {
            executor.execute { if (closed.get()) guarded(ifClosed) else guarded(block) }
        } catch (e: RejectedExecutionException) {
            if (!closed.get()) logger.warn("Waggle event thread refused a task: was its executor shut down?", e)
            guarded(ifClosed)
        }
    }

    /** Runs [block] on the event thread after [delay]. Null when the executor refuses it. */
    private fun schedule(delay: Duration, block: () -> Unit): ScheduledFuture<*>? = try {
        executor.schedule({ if (!closed.get()) guarded(block) }, delay.toMillis(), TimeUnit.MILLISECONDS)
    } catch (e: RejectedExecutionException) {
        if (!closed.get()) logger.warn("Waggle event thread refused a task: was its executor shut down?", e)
        null
    }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            rethrowIfFatal(e)
            logger.error("Unexpected error on the Waggle event thread", e)
        }
    }

    /**
     * Application code may throw any Error and we carry on (a listener's NotImplementedError must
     * not skip the others), except a VirtualMachineError such as OutOfMemoryError, which we never
     * swallow.
     */
    private fun rethrowIfFatal(e: Throwable) {
        if (e is VirtualMachineError) throw e
    }
}

/**
 * One daemon thread. Cancelled timers leave its queue at once instead of when they would have
 * fired, and on shutdown the pending ones are dropped: the thread then ends as soon as the tasks
 * already queued, such as the cleanup [Waggle.close] queues, have run.
 */
private fun defaultExecutor(): ScheduledExecutorService =
    ScheduledThreadPoolExecutor(1) { r -> Thread(r, "waggle-event-thread").also { it.isDaemon = true } }
        .apply {
            removeOnCancelPolicy = true
            executeExistingDelayedTasksAfterShutdownPolicy = false
            continueExistingPeriodicTasksAfterShutdownPolicy = false
        }

/**
 * The serialized size of an ObjectPieces with fields of these lengths (null: absent), computed as
 * a Long: two arrays near the Int limit would wrap an Int sum negative.
 */
internal fun waggleFrameSize(objectIdSize: Int, metadataSize: Int?, piecesSize: Int?): Long {
    fun field(number: Int, length: Int): Long =
        CodedOutputStream.computeTagSize(number).toLong() + CodedOutputStream.computeUInt32SizeNoTag(length) + length
    return field(OBJECT_ID_FIELD, objectIdSize) +
        (metadataSize?.let { field(PIECES_METADATA_FIELD, it) } ?: 0L) +
        (piecesSize?.let { field(PIECES_FIELD, it) } ?: 0L)
}

/**
 * Points where tests observe or interfere with Waggle. Unset, they cost one volatile read. Hidden
 * from Java, like the property that holds them.
 */
internal class WaggleTestHooks {
    /** Runs on the event thread right after a subscription stream is requested from the muxer. */
    @Volatile
    @get:JvmSynthetic
    @set:JvmSynthetic
    var afterStreamRequested: (() -> Unit)? = null

    /** Runs where send builds its message, to make that step throw. */
    @Volatile
    @get:JvmSynthetic
    @set:JvmSynthetic
    var beforeSendBuild: (() -> Unit)? = null

    /** Runs on the event thread as it writes a subscription stream's handshake. */
    @Volatile
    @get:JvmSynthetic
    @set:JvmSynthetic
    var handshakeWritten: (() -> Unit)? = null

    /** Runs on the stream's Netty thread each time a frame read is queued for the event thread. */
    @Volatile
    @get:JvmSynthetic
    @set:JvmSynthetic
    var frameQueued: (() -> Unit)? = null

    /** Gets each inbound stream's handshake timeout, as scheduled on the stream's Netty event loop. */
    @Volatile
    @get:JvmSynthetic
    @set:JvmSynthetic
    var handshakeTimeoutScheduled: ((java.util.concurrent.Future<*>) -> Unit)? = null
}
