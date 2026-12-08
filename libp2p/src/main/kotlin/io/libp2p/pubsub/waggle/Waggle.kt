package io.libp2p.pubsub.waggle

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
import io.netty.channel.Channel
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.codec.protobuf.ProtobufDecoder
import io.netty.handler.codec.protobuf.ProtobufEncoder
import io.netty.handler.codec.protobuf.ProtobufVarint32LengthFieldPrepender
import org.slf4j.LoggerFactory
import waggle.pb.WaggleRpc.ObjectPieces
import waggle.pb.WaggleRpc.TopicSubscription
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

const val WAGGLE_PROTOCOL_ID = "/waggle/1.0"

/**
 * Transport for the Waggle pubsub protocol (libp2p/specs#732, r1 draft).
 *
 * Experimental: the spec is a working draft and this API will change with it. Nothing here is
 * active unless an application creates an instance and registers it on a Host with
 * `protocols { +waggle }`.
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
 * Flow control: a message counts against its connection's budget (messages and bytes) from the
 * moment it is handed to the stream until the write completes; over budget, sends fail fast. This
 * bounds memory wherever the stream reports real write progress. Yamux and Mplex streams in
 * jvm-libp2p complete writes as soon as the muxer has buffered them, so there the muxer's own
 * buffer limit (which closes the connection when exceeded) is the effective bound.
 *
 * All state lives on a single event thread; handlers and listeners are called on it.
 */
class Waggle @JvmOverloads constructor(
    private val config: WaggleConfig = WaggleConfig(),
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "waggle-event-thread").also { it.isDaemon = true }
    }
) : ProtocolBinding<Unit>, ConnectionHandler {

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

        /** Streams we opened, by topic: we read ObjectPieces from them. Only on the peer's primary connection. */
        val recvStreams = HashMap<WBytes, Stream>()
        val opening = HashSet<WBytes>()
        val reopenAttempts = HashMap<WBytes, Int>()
        var inboundStreams = 0
        var queuedMessages = 0
        var queuedBytes = 0L
    }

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
    fun subscribe(topic: ByteArray, handler: WaggleTopicHandler): CompletableFuture<Unit> = submit {
        val t = WBytes(topic.copyOf())
        check(t !in subscribedTopics) { "already subscribed to this topic" }
        subscribedTopics[t] = handler
        peers.values.forEach { peer -> peer.primary?.also { openRecvStream(it, t) } }
    }

    /** Closes our subscription streams for [topic]. */
    fun unsubscribe(topic: ByteArray): CompletableFuture<Unit> = submit {
        val t = WBytes(topic)
        if (subscribedTopics.remove(t) != null) {
            connections.values.forEach { it.recvStreams.remove(t)?.close() }
        }
    }

    /**
     * Sends one message to [peer] on [topic]. The peer has to be subscribed to the topic with us;
     * we do not. Messages to one peer on one topic are written in the order they were sent.
     *
     * Completes when the message has been written to the stream. Fails, without queueing
     * anything, with [PeerNotSubscribedException], [QueueFullException], or
     * [IllegalArgumentException] when the message exceeds `maxFrameSize`.
     */
    fun send(
        topic: ByteArray,
        peer: PeerId,
        objectId: ByteArray,
        metadata: ByteArray?,
        pieces: ByteArray?
    ): CompletableFuture<Unit> {
        val written = CompletableFuture<Unit>()
        submit {
            val (cs, sendStream) = peers[peer]?.sendStream(WBytes(topic)) ?: throw PeerNotSubscribedException()
            val builder = ObjectPieces.newBuilder().setObjectID(ByteString.copyFrom(objectId))
            metadata?.also { builder.piecesMetadata = ByteString.copyFrom(it) }
            pieces?.also { builder.pieces = ByteString.copyFrom(it) }
            val msg = builder.build()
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
                    // A stream that cannot be written to is no subscription any more. A QUIC peer
                    // that stopped reading shows up only here, as a failed write.
                    sendStream.stream.close()
                }
            }
        }.whenComplete { _, error -> if (error != null) written.completeExceptionally(error.cause ?: error) }
        return written
    }

    /** Peers that currently hold a subscription to [topic] with us. */
    fun subscribers(topic: ByteArray): CompletableFuture<Set<PeerId>> = submit {
        val t = WBytes(topic)
        peers.values.filter { it.sendStream(t) != null }.map { it.peerId }.toSet()
    }

    // ---- libp2p wiring ------------------------------------------------------------------------

    override fun handleConnection(conn: Connection) {
        onEventThread { connState(conn) }
    }

    /** Responder side: the remote opened a stream to subscribe to one of our topics. */
    override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out Unit> {
        val stream = ch as Stream
        if (stream.isInitiator) {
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
        onEventThread {
            // Counted from stream open, so half-open streams cannot exceed the cap.
            val cs = connState(stream.connection) ?: return@onEventThread
            cs.inboundStreams++
            stream.closeFuture().thenRun { onEventThread { cs.inboundStreams-- } }
            if (cs.inboundStreams > config.maxInboundStreamsPerConnection) {
                logger.debug("Too many inbound Waggle streams from {}", cs.peer.peerId)
                stream.close()
            }
            executor.schedule(
                {
                    guarded {
                        if (cs.sendStreams.values.none { it === handler } && !stream.closeFuture().isDone) {
                            logger.debug("No Waggle handshake from {} in time", cs.peer.peerId)
                            stream.close()
                        }
                    }
                },
                config.handshakeTimeout.toMillis(),
                TimeUnit.MILLISECONDS
            )
        }
        return CompletableFuture.completedFuture(Unit)
    }

    /** Initiator side: one binding instance per stream, because the topic is a per-stream parameter. */
    private inner class SubscribeBinding(private val topic: WBytes) : ProtocolBinding<Stream> {
        override val protocolDescriptor = ProtocolDescriptor(WAGGLE_PROTOCOL_ID)

        override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out Stream> {
            val stream = ch as Stream
            stream.pushHandler(LimitedProtobufVarint32FrameDecoder(config.maxFrameSize))
            stream.pushHandler(ProtobufVarint32LengthFieldPrepender())
            stream.pushHandler(ProtobufDecoder(ObjectPieces.getDefaultInstance()))
            stream.pushHandler(ProtobufEncoder())
            stream.pushHandler(RecvStreamHandler(stream, topic))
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
            onEventThread { remoteSubscribed(this, topic) }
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
    private inner class RecvStreamHandler(private val stream: Stream, private val topic: WBytes) :
        ChannelInboundHandlerAdapter() {

        override fun handlerAdded(ctx: ChannelHandlerContext) {
            // The handshake cannot be written from initChannel: at that point the multistream
            // negotiation handlers are still in the pipeline and would add their own length
            // prefix. They are removed later in the same event loop task, so queue the write
            // behind it.
            ctx.executor().execute {
                ctx.writeAndFlush(TopicSubscription.newBuilder().setTopicID(ByteString.copyFrom(topic.array)).build())
            }
        }

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            msg as ObjectPieces
            onEventThread { handleReceived(stream.connection, topic, msg) }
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
        cs.connection.muxerSession().createStream(SubscribeBinding(topic)).controller
            .whenComplete { stream, error ->
                onEventThread {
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
        if (!wantsRecvStream(cs, topic)) return

        val attempts = cs.reopenAttempts[topic] ?: 0
        val willRetry = attempts < config.maxReopenAttempts
        notifyStreamFailed(cs, topic, null, willRetry)
        if (!willRetry) return
        cs.reopenAttempts[topic] = attempts + 1
        val delay = (config.reopenInitialBackoff.toMillis() shl attempts.coerceAtMost(20))
            .coerceAtMost(config.reopenMaxBackoff.toMillis())
        executor.schedule(
            { guarded { if (wantsRecvStream(cs, topic)) openRecvStream(cs, topic) } },
            delay,
            TimeUnit.MILLISECONDS
        )
    }

    private fun notifyStreamFailed(cs: ConnState, topic: WBytes, cause: Throwable?, willRetry: Boolean) {
        listeners.forEach { it.onStreamFailed(cs.peer.peerId, cs.connection, topic.array, cause, willRetry) }
    }

    private fun remoteSubscribed(handler: SendStreamHandler, topic: WBytes) {
        val stream = handler.stream
        val cs = connState(stream.connection)
        if (cs == null ||
            topic.array.size > config.maxTopicIdSize ||
            topic in cs.sendStreams ||
            !config.topicFilter(topic.array)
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
                    listeners.forEach { it.onUnsubscribed(peer.peerId, cs.connection, topic.array) }
                }
            }
        }
        listeners.forEach { it.onSubscribed(peer.peerId, cs.connection, topic.array) }
    }

    private fun handleReceived(conn: Connection, topic: WBytes, msg: ObjectPieces) {
        val cs = connections[conn] ?: return
        val handler = subscribedTopics[topic] ?: return
        cs.reopenAttempts.remove(topic)
        handler.onMessage(
            cs.peer.peerId,
            conn,
            msg.objectID.toByteArray(),
            if (msg.hasPiecesMetadata()) msg.piecesMetadata.toByteArray() else null,
            if (msg.hasPieces()) msg.pieces.toByteArray() else null
        )
    }

    private fun <T> submit(block: () -> T): CompletableFuture<T> = CompletableFuture.supplyAsync(block, executor)

    /** Runs [block] on the event thread. A failure is logged, never silently dropped. */
    private fun onEventThread(block: () -> Unit) {
        executor.execute { guarded(block) }
    }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            logger.error("Unexpected error on the Waggle event thread", e)
        }
    }
}
