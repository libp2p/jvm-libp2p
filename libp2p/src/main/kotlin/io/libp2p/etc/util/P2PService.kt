package io.libp2p.etc.util

import io.libp2p.core.InternalErrorException
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.StreamNotActiveException
import io.libp2p.etc.types.completedExceptionally
import io.libp2p.etc.types.submitAsync
import io.libp2p.etc.types.toVoidCompletableFuture
import io.libp2p.etc.util.netty.mux.RemoteWriteClosed
import io.libp2p.transport.implementation.P2PChannelOverNetty
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.util.ReferenceCountUtil
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

private val logger = LoggerFactory.getLogger(P2PService::class.java)

/**
 * Base class for a service which manages many streams from different peers
 *
 * The service logic is expected to be complex, inbound messages/events from several
 * streams are expected to come on different threads and thus synchronisation could
 * be a severe problem. To handle this safely [P2PService] class supplies
 * [executor] backed by a single event thread where all the service logic should be processed
 * All stream callbacks are passed to this executor and all the client calls of the
 * service API should be executed on this thread to be thread-safe.
 * Consider using the following helpers [runOnEventThread], [submitOnEventThread], [submitAsyncOnEventThread]
 * or use the [executor] directly
 *
 * @param executor Executor backed by a single event thread
 * It is only safe to perform any service logic via this executor
 */
abstract class P2PService(
    protected val executor: ScheduledExecutorService
) {

    private val peersMutable = mutableListOf<PeerHandler>()

    /**
     * List of connected peers.
     * Note that connected peer could not be ready for writing yet, so consider [activePeers]
     * if any data is to be send
     */
    val peers: List<PeerHandler> = peersMutable

    private val activePeersMutable = mutableListOf<PeerHandler>()

    /**
     * List of active peers to which data could be written
     */
    val activePeers: List<PeerHandler> = activePeersMutable

    private val peerIdToPeerHandlerMapMutable = mutableMapOf<PeerId, PeerHandler>()

    /**
     * Maps [PeerId] to [PeerHandler] instance for connected peers
     */
    val peerIdToPeerHandlerMap: Map<PeerId, PeerHandler> = peerIdToPeerHandlerMapMutable

    /**
     * Represents a single stream
     */
    open inner class StreamHandler(val stream: Stream) : ChannelInboundHandlerAdapter() {
        var ctx: ChannelHandlerContext? = null
        var closed = false
        var aborted = false // indicates that stream was closed on init and [peerHandler] may not be initialized
        private var peerHandler: PeerHandler? = null

        /**
         * Whether the underlying channel is closed already. Unlike [closed] this is true as soon as
         * the channel closes, before the channel unregistration reaches the event thread. Read from
         * the [stream] rather than set up in [handlerAdded], so that it holds for subclasses
         * overriding that without calling super. The Netty close future is preferred over
         * [Stream.closeFuture], which may complete later, on the channel's event loop.
         */
        val isChannelClosed: Boolean
            get() = (stream as? P2PChannelOverNetty)?.nettyChannel?.closeFuture()?.isDone
                ?: stream.closeFuture().isDone

        override fun handlerAdded(ctx: ChannelHandlerContext?) {
            runOnEventThread {
                streamAdded(this)
            }
        }

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            runOnEventThread(peerHandler, msg) {
                try {
                    streamInbound(this, msg)
                } finally {
                    ReferenceCountUtil.release(msg)
                }
            }
        }

        override fun channelActive(ctx: ChannelHandlerContext) {
            this.ctx = ctx
            runOnEventThread(peerHandler) {
                streamActive(this)
            }
        }

        override fun channelWritabilityChanged(ctx: ChannelHandlerContext) {
            peerHandler?.onStreamWriteabilityChanged(this, ctx.channel().isWritable)
        }

        override fun channelUnregistered(ctx: ChannelHandlerContext?) {
            closed = true
            runOnEventThread(peerHandler) {
                this.ctx = null
                streamDisconnected(this)
            }
        }

        override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
            if (evt is RemoteWriteClosed) {
                // The remote closed the stream, which over QUIC, or with a FIN on a muxer, only
                // half-closes it here. Like go-libp2p-pubsub on EOF, the peer is gone then.
                stream.close()
            } else {
                ctx.fireUserEventTriggered(evt)
            }
        }

        override fun exceptionCaught(ctx: ChannelHandlerContext?, cause: Throwable) {
            runOnEventThread(peerHandler) {
                streamException(this, cause)
            }
        }

        /**
         * Closes this stream if [writeFuture], a write to it, fails. A failed write means the stream
         * can't carry our data any more, and that may show nowhere else: a QUIC STOP_SENDING from the
         * remote fails every write to the stream but reaches no handler, and leaves the stream open.
         * Writing on would lose all our messages to the peer without anything noticing. Like
         * go-libp2p-pubsub, which resets the stream on a write error, close it, which drops the peer
         * and lets the service open a new stream to it.
         */
        internal fun closeOnWriteFailure(writeFuture: ChannelFuture): ChannelFuture =
            writeFuture.addListener {
                // a closed channel failing the writes still queued on it needs no closing
                if (!it.isSuccess && writeFuture.channel().isOpen) {
                    logger.debug("Closing stream {} as a write to it failed", stream, it.cause())
                    stream.close()
                }
            }

        fun initPeerHandler(handler: PeerHandler) {
            peerHandler = handler
        }

        fun getPeerHandler() = peerHandler ?: throw InternalErrorException("[peerHandler] not initialized yet")

        /**
         * Close on stream initialize without setting the [peerHandler]
         */
        fun closeAbruptly() {
            aborted = true
            stream.close()
        }
    }

    /**
     * Represents a peer connection (which can have more than one underlying [Stream]s)
     * Use this handler's [writeAndFlush] instead of [StreamHandler.ctx] directly
     * to write data to the peer
     */
    open inner class PeerHandler(val streamHandler: StreamHandler) {
        open val peerId = streamHandler.stream.remotePeerId()

        /**
         * Set when the handler is removed from [peers], which happens as soon as the first of the
         * peer's streams closes. Callbacks of the peer's other stream can still be queued behind
         * that removal, and anything they create is keyed by a handler whose disconnect has already
         * been and gone, so nothing would release it. Those callbacks do nothing once this is set.
         */
        var isDisconnected = false
            internal set

        private val backpressureAwarePump = BackpressureAwarePump(
            messageWriter = BackpressureAwareAsyncWriter.createFromStreamHandler(this),
            messageSupplier = {
                submitOnEventThread {
                    pollOutboundMessage(this)
                }
            }
        )

        open fun writeAndFlush(msg: Any): CompletableFuture<Unit> {
            val ctx = streamHandler.ctx ?: return completedExceptionally(StreamNotActiveException())
            return streamHandler.closeOnWriteFailure(ctx.writeAndFlush(msg)).toVoidCompletableFuture()
        }
        open fun isActive() = streamHandler.ctx != null
        open fun getInboundHandler(): StreamHandler? = streamHandler
        open fun getOutboundHandler(): StreamHandler? = streamHandler

        internal fun onStreamWriteabilityChanged(streamHandler: StreamHandler, isWriteable: Boolean) {
            if (streamHandler == getOutboundHandler()) {
                backpressureAwarePump.onChannelWritabilityChanged(isWriteable)
            }
        }
        internal fun onNewOutboundData() {
            backpressureAwarePump.onNewOutboundData()
        }
        override fun toString(): String {
            return "PeerHandler(peerId=$peerId, stream=${streamHandler.stream})"
        }
    }

    /**
     * Adds a new stream to service. This method should **synchronously** init the underlying
     * [io.netty.channel.Channel]
     *
     * **Don't** initialize the channel on event thread! Any service logic related to adding a new stream
     * should be performed within [streamAdded] callback (which is invoked on event thread)
     */
    open fun addNewStream(stream: Stream) = initChannel(StreamHandler(stream))

    /**
     * Callback to initialize the [Stream] underlying [io.netty.channel.Channel]
     *
     * Is invoked **not** on the event thread
     * [io.netty.channel.Channel] initialization must be performed **synchronously on the caller thread**.
     * **Don't** initialize the channel on event thread!
     * Any service logic related to adding a new stream could be performed
     * within overridden [streamAdded] callback (which is invoked on event thread)
     */
    protected abstract fun initChannel(streamHandler: StreamHandler)

    protected open fun streamAdded(streamHandler: StreamHandler) {
        val peerHandler = createPeerHandler(streamHandler)
        streamHandler.initPeerHandler(peerHandler)
        peersMutable += peerHandler
        peerIdToPeerHandlerMapMutable[peerHandler.peerId] = peerHandler
    }

    protected open fun createPeerHandler(streamHandler: StreamHandler) = PeerHandler(streamHandler)

    protected open fun streamActive(stream: StreamHandler) {
        if (stream.aborted) return
        val peerHandler = stream.getPeerHandler()
        if (peerHandler.isDisconnected) return
        activePeersMutable += peerHandler
        onPeerActive(peerHandler)
    }

    protected open fun streamDisconnected(stream: StreamHandler) {
        if (stream.aborted) return
        val peerHandler = stream.getPeerHandler()
        peerHandler.isDisconnected = true
        activePeersMutable -= peerHandler
        val wasConnected = peersMutable.remove(peerHandler)
        // The peer may have reconnected since its other stream closed, and that new handler's
        // mapping is not ours to remove.
        peerIdToPeerHandlerMapMutable.remove(peerHandler.peerId, peerHandler)
        // Teardown first, notification last: a listener throwing is not a reason to leave the
        // peer's streams open or its state behind, nor is a teardown step throwing a reason to
        // skip the ones after it or the notification. The first failure propagates, with any later
        // ones suppressed in it. The peer id state goes before the notification, since that may
        // bring the peer straight back and it must not inherit it.
        runAll(
            { closePeerStreams(peerHandler) },
            { releasePeerState(peerHandler) },
            { if (wasConnected) releasePeerIdState(peerHandler) },
            { if (wasConnected) onPeerDisconnected(peerHandler) }
        )
    }

    protected open fun streamException(stream: StreamHandler, cause: Throwable) {
        onPeerWireException(if (!stream.aborted) stream.getPeerHandler() else null, cause)
    }

    protected open fun streamInbound(stream: StreamHandler, msg: Any) {
        if (stream.aborted) return
        val peerHandler = stream.getPeerHandler()
        if (peerHandler.isDisconnected) {
            logger.debug("Dropping message from disconnected peer {}", peerHandler)
            onInboundDropped(peerHandler, msg)
            return
        }
        onInbound(peerHandler, msg)
    }

    /**
     * Notifies the service that outbound data is ready for [peer].
     * May be called from any thread; the message will be polled later via [pollOutboundMessage]
     * on the service event thread when the peer's outbound channel is writable.
     */
    protected fun notifyOutboundDataAvailable(peer: PeerHandler) {
        peer.onNewOutboundData()
    }

    /**
     * Invoked on event thread to poll the next outbound message for [peer].
     * The returned message is considered consumed and will be written exactly once.
     * Return `null` when there is no outbound message ready for this peer.
     */
    protected abstract fun pollOutboundMessage(peer: PeerHandler): MessageAndPromise?

    /**
     * Callback notifies that the peer is active and ready for writing data
     * Invoked on event thread
     */
    protected abstract fun onPeerActive(peer: PeerHandler)

    /**
     * Callback notifies that the peer stream was disconnected
     * Invoked on event thread, once, when the first of the peer's streams closes
     */
    protected abstract fun onPeerDisconnected(peer: PeerHandler)

    /**
     * Closes the streams of a peer that is being disconnected. Invoked on event thread for every
     * stream of the peer that closes, and before [onPeerDisconnected], so that a callback throwing
     * cannot leave a stream open. Must be idempotent.
     */
    protected open fun closePeerStreams(peer: PeerHandler) {}

    /**
     * Drops whatever the service keeps keyed by [peer]. Invoked on event thread for every stream of
     * the peer that closes, including the ones closing after [onPeerDisconnected] has already run,
     * so it must be idempotent. Keep it free of notifications: those belong in [onPeerDisconnected].
     */
    protected open fun releasePeerState(peer: PeerHandler) {}

    /**
     * Drops whatever the service keeps keyed by the peer's [PeerHandler.peerId] rather than by the
     * handler itself. Invoked on event thread exactly once, when the peer leaves [peers], and before
     * [onPeerDisconnected], so that a callback throwing cannot leave the state behind. It must not
     * go in [releasePeerState]: the peer can reconnect under a new handler before its old streams
     * have all closed, and a later close would then drop the state of that new connection.
     */
    protected open fun releasePeerIdState(peer: PeerHandler) {}

    /**
     * New data from the peer
     * Invoked on event thread
     */
    protected abstract fun onInbound(peer: PeerHandler, msg: Any)

    /**
     * Data from the peer discarded without reaching [onInbound], because the peer was already
     * disconnected when the message was read from its other stream. Invoked on event thread, with
     * [msg] still valid. Override to account for the drop; the service itself only logs it.
     */
    protected open fun onInboundDropped(peer: PeerHandler, msg: Any) {}

    /**
     * Notifies on error in peer wire communication
     * Invoked on event thread
     */
    protected open fun onPeerWireException(peer: PeerHandler?, cause: Throwable) {
        logger.warn("Error by peer $peer ", cause)
    }

    /**
     * Notifies on internal service error
     * @param peer optionally indicates which peer event caused error
     * @param msg optionally indicates what inbound message caused error
     */
    protected open fun onServiceException(peer: PeerHandler?, msg: Any?, cause: Throwable) {
        logger.warn("P2PService internal error on message $msg from peer $peer", cause)
    }

    /**
     * Executes the code on the service event thread
     */
    fun runOnEventThread(run: () -> Unit) = runOnEventThread(null, null, run)
    fun runOnEventThread(run: Runnable) = runOnEventThread(null, null) { run.run() }

    /**
     * Executes the code on the service event thread
     * Supply additional info which is reported to [onServiceException]
     */
    fun runOnEventThread(peer: PeerHandler? = null, msg: Any? = null, run: () -> Unit) = executor.execute {
        try {
            run()
        } catch (e: Exception) {
            onServiceException(peer, msg, e)
        }
    }

    /**
     * Executes the code on the service event thread after [delay]
     */
    fun scheduleOnEventThread(delay: Duration, run: () -> Unit) {
        executor.schedule(
            {
                try {
                    run()
                } catch (e: Exception) {
                    onServiceException(null, null, e)
                }
            },
            delay.toMillis(),
            TimeUnit.MILLISECONDS
        )
    }

    /**
     * Executes the code on the service event thread
     */
    fun <C> submitOnEventThread(run: () -> C): CompletableFuture<C> = CompletableFuture.supplyAsync({ run() }, executor)

    /**
     * Executes the code on the service event thread
     */
    fun <C> submitAsyncOnEventThread(run: () -> CompletableFuture<C>): CompletableFuture<C> = executor.submitAsync(run)
}
