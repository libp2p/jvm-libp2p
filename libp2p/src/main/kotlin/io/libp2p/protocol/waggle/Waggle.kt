package io.libp2p.protocol.waggle

import com.google.protobuf.ByteString
import io.libp2p.core.Connection
import io.libp2p.core.ConnectionHandler
import io.libp2p.core.P2PChannel
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.multistream.ProtocolDescriptor
import io.libp2p.etc.types.WBytes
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

/**
 * Transport for the Waggle pubsub protocol (libp2p/specs#732, r1 draft).
 *
 * Experimental: the spec is a working draft and this API will change with it. Kotlin callers have
 * to opt in with [ExperimentalWaggleApi]; Java callers get no such check. Nothing here is active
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
 * All state lives on a single event thread; handlers and listeners are called on it.
 */
@ExperimentalWaggleApi
class Waggle private constructor(
    private val config: WaggleConfig,
    /** Internal for tests only. */
    internal val executor: ScheduledExecutorService,
    /** True when we created [executor], and so shut it down on [close]. */
    private val ownsExecutor: Boolean
) : ProtocolBinding<Unit>, ConnectionHandler, AutoCloseable {

    /** Runs on its own event thread, which [close] shuts down. */
    @JvmOverloads
    constructor(config: WaggleConfig = WaggleConfig()) : this(config, defaultExecutor(), true)

    /**
     * Runs on [executor], which has to be single threaded. [close] leaves it running. Waggle
     * cancels its timers on [close] and when a connection goes away; unless [executor] removes
     * cancelled tasks from its queue (`ScheduledThreadPoolExecutor.removeOnCancelPolicy`), a
     * cancelled timer keeps the state it refers to reachable until it would have fired, up to
     * `reopenMaxBackoff` or `handshakeTimeout`.
     */
    constructor(config: WaggleConfig, executor: ScheduledExecutorService) : this(config, executor, false)

    private val logger = LoggerFactory.getLogger(Waggle::class.java)

    override val protocolDescriptor = ProtocolDescriptor(WAGGLE_PROTOCOL_ID)

    private val listeners = CopyOnWriteArrayList<WaggleEventListener>()

    private class PeerState(val peerId: PeerId) {
        val connections = ArrayList<ConnState>()

        /** The connection our own subscription streams are on. */
        var primary: ConnState? = null

        /** The stream to write [topic]'s messages to: on the primary connection if the remote subscribed there. */
        fun sendStream(topic: WBytes): Pair<ConnState, SendStreamHandler>? {
            primary?.also { p -> p.sendStreams[topic]?.also { return p to it } }
            for (cs in connections) cs.sendStreams[topic]?.also { return cs to it }
            return null
        }
    }

    private class ConnState(val connection: Connection, val peer: PeerState) {
        /** Streams the remote opened, by topic: we write ObjectPieces to them. */
        val sendStreams = HashMap<WBytes, SendStreamHandler>()

        /** Streams the remote opened that have not sent their TopicSubscription yet, with their timeout. */
        val pendingHandshakes = HashMap<Stream, ScheduledFuture<*>>()

        /** Streams we opened, by topic: we read ObjectPieces from them. Only on the peer's primary connection. */
        val recvStreams = HashMap<WBytes, Stream>()
        val opening = HashSet<WBytes>()
        val reopenAttempts = HashMap<WBytes, Int>()

        /** Pending reopens of streams in [recvStreams], by topic. */
        val reopenTimers = HashMap<WBytes, ScheduledFuture<*>>()

        /**
         * Cancels every timer of this connection. With an executor that removes cancelled tasks
         * (removeOnCancelPolicy, as the default one does) they then no longer keep it reachable;
         * other executors hold on to a cancelled task until it would have fired.
         */
        fun cancelTimers() {
            pendingHandshakes.values.forEach { it.cancel(false) }
            reopenTimers.values.forEach { it.cancel(false) }
            reopenTimers.clear()
        }
        var inboundStreams = 0
        var queuedMessages = 0
        var queuedBytes = 0L

        /** Messages read from this connection and not yet handled. Also touched from Netty threads. */
        val inboundMessages = AtomicInteger()
        val inboundBytes = AtomicLong()
    }

    /** Set once by [close]; from then on event thread tasks are dropped and API calls fail. */
    private val closed = AtomicBoolean(false)

    // Everything below is confined to the event thread.
    private val subscribedTopics = HashMap<WBytes, WaggleTopicHandler>()
    private val connections = HashMap<Connection, ConnState>()
    private val peers = HashMap<PeerId, PeerState>()

    fun addListener(listener: WaggleEventListener) {
        listeners += listener
    }

    fun removeListener(listener: WaggleEventListener) {
        listeners -= listener
    }

    // ---- Public API ---------------------------------------------------------------------------

    /**
     * Opens a subscription stream for [topic] to every current and future peer. Every message a
     * peer sends on it goes to [handler]. Fails if the topic is already subscribed.
     */
    fun subscribe(topic: ByteArray, handler: WaggleTopicHandler): CompletableFuture<Unit> {
        // Copied here, not on the event thread: the caller may reuse its buffer once we return.
        val t = WBytes(topic.copyOf())
        return submit { subscribe(t, handler) }
    }

    private fun subscribe(t: WBytes, handler: WaggleTopicHandler) {
        check(t !in subscribedTopics) { "already subscribed to this topic" }
        subscribedTopics[t] = handler
        peers.values.forEach { peer -> peer.primary?.also { openRecvStream(it, t) } }
    }

    /** Closes our subscription streams for [topic]. */
    fun unsubscribe(topic: ByteArray): CompletableFuture<Unit> {
        val t = WBytes(topic.copyOf())
        return submit {
            if (subscribedTopics.remove(t) != null) {
                connections.values.forEach { cs ->
                    cs.recvStreams.remove(t)?.close()
                    cs.reopenTimers.remove(t)?.cancel(false)
                    // A later subscribe starts afresh, even for a topic we had given up on.
                    cs.reopenAttempts.remove(t)
                }
            }
        }
    }

    /**
     * Sends one message to [peer] on [topic]. The peer has to be subscribed to the topic with us;
     * we do not. Messages to one peer on one topic are written in the order they were sent.
     *
     * Completes when the message has been written to the stream. Fails, without queueing
     * anything, with [PeerNotSubscribedException], [QueueFullException],
     * [IllegalArgumentException] when the message exceeds `maxFrameSize`, or
     * [IllegalStateException] once this instance is closed.
     *
     * All arrays are copied before this returns, so the caller may reuse them.
     */
    fun send(
        topic: ByteArray,
        peer: PeerId,
        objectId: ByteArray,
        metadata: ByteArray?,
        pieces: ByteArray?
    ): CompletableFuture<Unit> {
        // Built here, not on the event thread: ByteString.copyFrom copies, and the caller may reuse
        // its buffers once we return.
        val t = WBytes(topic.copyOf())
        val builder = ObjectPieces.newBuilder().setObjectID(ByteString.copyFrom(objectId))
        metadata?.also { builder.piecesMetadata = ByteString.copyFrom(it) }
        pieces?.also { builder.pieces = ByteString.copyFrom(it) }
        val msg = builder.build()
        val written = CompletableFuture<Unit>()
        submit {
            val (cs, sendStream) = peers[peer]?.sendStream(t) ?: throw PeerNotSubscribedException()
            val size = msg.serializedSize
            require(size <= config.maxFrameSize) { "frame of $size bytes exceeds maxFrameSize ${config.maxFrameSize}" }
            if (cs.queuedMessages >= config.maxQueuedMessagesPerConnection ||
                cs.queuedBytes + size > config.maxQueuedBytesPerConnection
            ) {
                throw QueueFullException()
            }
            // The budget is released by the write's own future, which completes in every case,
            // including a stream that closed before our cleanup removed it from sendStreams.
            val future = sendStream.write(msg)
            cs.queuedMessages++
            cs.queuedBytes += size
            future.addListener { result ->
                onEventThread {
                    cs.queuedMessages--
                    cs.queuedBytes -= size
                }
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
        }.whenComplete { _, error -> if (error != null) written.completeExceptionally(error) }
        return written
    }

    /** Peers that currently hold a subscription to [topic] with us. */
    fun subscribers(topic: ByteArray): CompletableFuture<Set<PeerId>> {
        val t = WBytes(topic.copyOf())
        return submit { peers.values.filter { it.sendStream(t) != null }.map { it.peerId }.toSet() }
    }

    /**
     * Closes every Waggle stream and drops all state. The streams close asynchronously; API calls
     * made after this fail with [IllegalStateException]. Shuts down the event thread if this
     * instance created it, never an executor the application passed in. Idempotent.
     *
     * The instance stays registered on its Host, if it was: inbound Waggle streams are then closed
     * as they arrive.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            executor.execute {
                guarded {
                    connections.values.forEach { cs ->
                        cs.cancelTimers()
                        cs.recvStreams.values.forEach { it.close() }
                        cs.sendStreams.values.forEach { it.stream.close() }
                        cs.pendingHandshakes.keys.forEach { it.close() }
                    }
                    connections.clear()
                    peers.clear()
                    subscribedTopics.clear()
                }
            }
        } catch (e: RejectedExecutionException) {
            logger.debug("Waggle event thread already shut down, state not released", e)
        }
        if (ownsExecutor) executor.shutdown()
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
        stream.pushHandler(LimitedProtobufVarint32FrameDecoder(config.maxFrameSize))
        stream.pushHandler(ProtobufVarint32LengthFieldPrepender())
        stream.pushHandler(ProtobufDecoder(TopicSubscription.getDefaultInstance()))
        stream.pushHandler(ProtobufEncoder())
        val handler = SendStreamHandler(stream)
        stream.pushHandler(handler)
        onEventThread(ifClosed = { stream.close() }) {
            // Counted from stream open, so half-open streams cannot exceed the cap.
            val cs = connState(stream.connection) ?: return@onEventThread
            cs.inboundStreams++
            if (cs.inboundStreams > config.maxInboundStreamsPerConnection) {
                logger.debug("Too many inbound Waggle streams from {}", cs.peer.peerId)
                stream.close()
            } else {
                schedule(config.handshakeTimeout) {
                    if (cs.pendingHandshakes.remove(stream) != null) {
                        logger.debug("No Waggle handshake from {} in time", cs.peer.peerId)
                        stream.close()
                    }
                }?.also { cs.pendingHandshakes[stream] = it }
            }
            stream.closeFuture().thenRun {
                onEventThread {
                    cs.inboundStreams--
                    cs.pendingHandshakes.remove(stream)?.cancel(false)
                }
            }
        }
        return CompletableFuture.completedFuture(Unit)
    }

    /** Initiator side: one binding instance per stream, because the topic is a per-stream parameter. */
    private inner class SubscribeBinding(private val cs: ConnState, private val topic: WBytes) : ProtocolBinding<Stream> {
        override val protocolDescriptor = ProtocolDescriptor(WAGGLE_PROTOCOL_ID)

        override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out Stream> {
            val stream = ch as Stream
            stream.pushHandler(LimitedProtobufVarint32FrameDecoder(config.maxFrameSize))
            stream.pushHandler(ProtobufVarint32LengthFieldPrepender())
            stream.pushHandler(ProtobufDecoder(ObjectPieces.getDefaultInstance()))
            stream.pushHandler(ProtobufEncoder())
            stream.pushHandler(RecvStreamHandler(stream, cs, topic))
            return CompletableFuture.completedFuture(stream)
        }
    }

    /** Handler on a stream the remote opened. Reads the handshake, then the stream is write-only. */
    private inner class SendStreamHandler(val stream: Stream) : ChannelInboundHandlerAdapter() {
        private var subscribed = false
        private lateinit var channel: Channel

        override fun handlerAdded(ctx: ChannelHandlerContext) {
            channel = ctx.channel()
        }

        /**
         * Writes [message] through the whole pipeline. Unlike [Stream.writeAndFlush] this returns the
         * write's future, which completes even when the stream is already closed and its handlers gone.
         */
        fun write(message: ObjectPieces): ChannelFuture = channel.writeAndFlush(message)

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            if (subscribed || msg !is TopicSubscription) {
                logger.debug("Unexpected message on a Waggle subscription stream from {}", stream.remotePeerId())
                stream.close()
                return
            }
            subscribed = true
            val topic = WBytes(msg.topicID.toByteArray())
            onEventThread(ifClosed = { stream.close() }) { remoteSubscribed(this, topic) }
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

    /** Handler on a stream we opened. Everything read is an ObjectPieces for the stream's topic. */
    private inner class RecvStreamHandler(
        private val stream: Stream,
        private val cs: ConnState,
        private val topic: WBytes
    ) : ChannelInboundHandlerAdapter() {
        private var overflowed = false

        override fun handlerAdded(ctx: ChannelHandlerContext) {
            // The handshake cannot be written from initChannel: at that point the multistream
            // negotiation handlers are still in the pipeline and would add their own length
            // prefix. They are removed later in the same event loop task, so queue the write
            // behind it.
            ctx.executor().execute {
                ctx.writeAndFlush(TopicSubscription.newBuilder().setTopicID(ByteString.copyFrom(topic.array)).build())
            }
        }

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
            onEventThread {
                try {
                    handleReceived(cs, topic, msg)
                } finally {
                    cs.inboundMessages.decrementAndGet()
                    cs.inboundBytes.addAndGet(-size)
                }
            }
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
        if (topic in cs.recvStreams || !cs.opening.add(topic)) return
        cs.connection.muxerSession().createStream(SubscribeBinding(cs, topic)).controller
            .whenComplete { stream, error ->
                onEventThread(ifClosed = { stream?.close() }) {
                    cs.opening -= topic
                    when {
                        error != null -> {
                            // Typically the peer does not speak Waggle. Reported, never retried.
                            if (connections[cs.connection] === cs) notifyStreamFailed(cs, topic, error, false)
                        }
                        !wantsRecvStream(cs, topic) || topic in cs.recvStreams -> stream.close()
                        else -> {
                            cs.recvStreams[topic] = stream
                            stream.closeFuture().thenRun { onEventThread { recvStreamClosed(cs, topic, stream) } }
                        }
                    }
                }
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
        notifyListeners { it.onStreamFailed(cs.peer.peerId, cs.connection, topic.array.copyOf(), cause, willRetry) }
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
        // The handshake is in: its timeout goes, and from here every path but acceptance closes the
        // stream, which also frees its slot under maxInboundStreamsPerConnection.
        val wasPending = cs?.pendingHandshakes?.remove(stream)?.also { it.cancel(false) } != null
        // A stream we refused (over the inbound stream cap, handshake timed out) or that has already
        // closed is no subscription, even if its handshake was read first. Its pending handshake
        // entry is gone in the first case, its closeFuture done in the second. A close still in
        // progress is caught by the closeFuture listener below, as an unsubscribe.
        if (cs == null ||
            !wasPending ||
            stream.closeFuture().isDone ||
            topic.array.size > config.maxTopicIdSize ||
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
                if (cs.sendStreams[topic] === handler) {
                    cs.sendStreams.remove(topic)
                    notifyListeners { it.onUnsubscribed(peer.peerId, cs.connection, topic.array.copyOf()) }
                }
            }
        }
        notifyListeners { it.onSubscribed(peer.peerId, cs.connection, topic.array.copyOf()) }
    }

    /** [WaggleConfig.topicFilter], with a filter that throws taken as a rejection. */
    private fun topicAllowed(topic: WBytes): Boolean = try {
        config.topicFilter(topic.array.copyOf())
    } catch (e: Throwable) {
        rethrowIfFatal(e)
        logger.warn("Waggle topic filter failed, rejecting the subscription", e)
        false
    }

    private fun handleReceived(cs: ConnState, topic: WBytes, msg: ObjectPieces) {
        if (connections[cs.connection] !== cs) return
        val handler = subscribedTopics[topic] ?: return
        cs.reopenAttempts.remove(topic)
        handler.onMessage(
            cs.peer.peerId,
            cs.connection,
            msg.objectID.toByteArray(),
            if (msg.hasPiecesMetadata()) msg.piecesMetadata.toByteArray() else null,
            if (msg.hasPieces()) msg.pieces.toByteArray() else null
        )
    }

    /**
     * Runs [block] on the event thread. The future completes with its result, or with the exception
     * it threw, unwrapped.
     */
    private fun <T> submit(block: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        val closedException = { IllegalStateException("Waggle is closed") }
        try {
            executor.execute {
                if (closed.get()) {
                    result.completeExceptionally(closedException())
                } else {
                    try {
                        result.complete(block())
                    } catch (e: Throwable) {
                        result.completeExceptionally(e)
                        rethrowIfFatal(e)
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            result.completeExceptionally(if (closed.get()) closedException() else e)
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
