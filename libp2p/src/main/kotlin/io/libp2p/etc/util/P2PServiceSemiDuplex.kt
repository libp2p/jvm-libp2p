package io.libp2p.etc.util

import io.libp2p.core.BadPeerException
import io.libp2p.core.SemiDuplexNoOutboundStreamException
import io.libp2p.core.Stream
import io.libp2p.etc.types.completedExceptionally
import io.libp2p.etc.types.toVoidCompletableFuture
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledExecutorService

/**
 * The service where communication between peers is performed via two [io.libp2p.core.Stream]s
 * They are initiated asynchronously by each peer. Initiated stream is used solely for writing data
 * and accepted steam is used solely for reading
 */
abstract class P2PServiceSemiDuplex(executor: ScheduledExecutorService) : P2PService(executor) {

    inner class SDPeerHandler(streamHandler: StreamHandler) : PeerHandler(streamHandler) {

        var otherStreamHandler: StreamHandler? = null

        override fun writeAndFlush(msg: Any): CompletableFuture<Unit> {
            val outboundHandler = getOutboundHandler()
            val ctx = outboundHandler?.ctx ?: return completedExceptionally(
                SemiDuplexNoOutboundStreamException("No active outbound stream to write data $msg")
            )
            return outboundHandler.closeOnWriteFailure(ctx.writeAndFlush(msg)).toVoidCompletableFuture()
        }

        override fun isActive() = getOutboundHandler()?.ctx != null

        override fun getInboundHandler() = if (streamHandler.stream.isInitiator) otherStreamHandler else streamHandler
        override fun getOutboundHandler() = if (streamHandler.stream.isInitiator) streamHandler else otherStreamHandler
    }

    override fun createPeerHandler(streamHandler: StreamHandler) = SDPeerHandler(streamHandler)

    override fun streamAdded(streamHandler: StreamHandler) {
        val stream = streamHandler.stream
        val peerHandler = peers.find { it.peerId == stream.remotePeerId() } as SDPeerHandler?
        val staleStream = peerHandler?.let(::closedStream)
        when {
            peerHandler == null -> super.streamAdded(streamHandler)
            staleStream != null -> {
                // the new stream gets a peer of its own even if dropping the stale one throws, and
                // the first failure propagates with a later one suppressed in it
                runAll({ streamDisconnected(staleStream) }, { super.streamAdded(streamHandler) })
            }
            peerHandler.otherStreamHandler != null -> {
                rejectStream(streamHandler, peerHandler)
                throw BadPeerException(
                    "Third stream $stream for peer ${peerHandler.peerId} which already has " +
                        "${peerHandler.streamHandler.stream} and ${peerHandler.otherStreamHandler?.stream}. Closing it"
                )
            }
            peerHandler.streamHandler.stream.isInitiator == stream.isInitiator -> {
                rejectStream(streamHandler, peerHandler)
                throw BadPeerException(
                    "Duplicate stream $stream with initiator = ${stream.isInitiator} for peer " +
                        "${peerHandler.peerId} which already has ${peerHandler.streamHandler.stream}. Closing it"
                )
            }
            else -> {
                peerHandler.otherStreamHandler = streamHandler
                streamHandler.initPeerHandler(peerHandler)
            }
        }
    }

    /**
     * A remote peer may reset one of our streams and open a new one right after, so that the new
     * stream is added before the unregistration of the reset one reaches the event thread. Pairing
     * the new stream with a peer whose other stream is gone would get the new stream closed as soon as
     * that unregistration is processed, so the stale peer is dropped first.
     *
     * @return a stream of [peerHandler] whose channel is closed already, if any
     */
    private fun closedStream(peerHandler: SDPeerHandler): StreamHandler? =
        listOfNotNull(peerHandler.streamHandler, peerHandler.otherStreamHandler)
            .firstOrNull { it.isChannelClosed }

    private fun rejectStream(streamHandler: StreamHandler, peerHandler: SDPeerHandler) {
        streamHandler.closeAbruptly()
        val kept = peerHandler.getOutboundHandler()
        if (streamHandler.stream.isInitiator && kept != null) {
            outboundStreamRejected(streamHandler.stream, kept.stream)
        }
    }

    /**
     * Invoked on the event thread once our outbound stream [rejected] was closed because the peer
     * already has the outbound stream [kept], which stays in use
     */
    protected open fun outboundStreamRejected(rejected: Stream, kept: Stream) {}

    override fun streamActive(stream: StreamHandler) {
        if (!stream.aborted && stream == (stream.getPeerHandler() as SDPeerHandler).getOutboundHandler()) {
            // invoke streamActive only when outbound handler is activated
            super.streamActive(stream)
        }
    }

    override fun closePeerStreams(peer: PeerHandler) {
        // Close the peer's other stream too. Closing the channel rather than the handler context,
        // because a stream added but not yet active has no context, and leaving it open would
        // leave the peer with a stream nothing reads from or writes to.
        peer as SDPeerHandler
        if (!peer.streamHandler.closed) peer.streamHandler.stream.close()
        if (peer.otherStreamHandler?.closed == false) peer.otherStreamHandler?.stream?.close()
    }

    /** Nothing to notify here: the peer's streams are closed by [closePeerStreams]. */
    override fun onPeerDisconnected(peer: PeerHandler) {}
}
