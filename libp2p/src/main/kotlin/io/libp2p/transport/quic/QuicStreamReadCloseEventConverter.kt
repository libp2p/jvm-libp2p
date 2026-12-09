package io.libp2p.transport.quic

import io.libp2p.etc.util.netty.mux.RemoteWriteClosed
import io.netty.channel.ChannelHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.socket.ChannelInputShutdownReadComplete
import io.netty.channel.socket.ChannelOutputShutdownException
import io.netty.handler.codec.quic.QuicStreamResetException
import org.slf4j.LoggerFactory

/**
 * Convert QUIC library specific events on remote stream close to Libp2p specific behavior
 */
class QuicStreamReadCloseEventConverter : ChannelInboundHandlerAdapter() {

    companion object {
        // Netty's quiche codec (QuicheQuicStreamChannel) raises ChannelOutputShutdownException with
        // exactly this message when the remote sent STOP_SENDING. The only other message it uses is
        // "Fin was sent already" for a local write-after-FIN, which must NOT be swallowed.
        private const val STOP_SENDING_MESSAGE = "STOP_SENDING frame received"

        private val logger = LoggerFactory.getLogger(QuicStreamReadCloseEventConverter::class.java)
    }

    override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
        if (evt == ChannelInputShutdownReadComplete.INSTANCE) {
            ctx.fireUserEventTriggered(RemoteWriteClosed)
        } else {
            super.userEventTriggered(ctx, evt)
        }
    }

    override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
        when {
            cause is QuicStreamResetException -> {
                // The remote peer reset the stream. The muxer-based transports close the
                // stream quietly in this case (see AbstractMuxHandler.onRemoteClose), so match
                // that instead of surfacing the exception. Netty closes the stream channel
                // itself after a reset only if our FIN was already sent, otherwise it stays
                // open, so close it here to not leak it.
                ctx.close()
            }
            cause is ChannelOutputShutdownException && cause.message == STOP_SENDING_MESSAGE -> {
                // The remote peer sent STOP_SENDING: it no longer wants to read from this stream,
                // so Netty fails our queued writes with this exception. This is a benign half-close
                // — only our write side is affected; the read side may still deliver data — so we
                // swallow it rather than surfacing a spurious error to application handlers, and we
                // do NOT close the channel (matching Netty's own "should not close the channel"
                // handling of STOP_SENDING). Other ChannelOutputShutdownException causes (e.g. a
                // local write after the FIN was sent) fall through to be propagated below: for
                // writeAndFlush with a void promise this pipeline exception is the only signal that
                // bytes were not accepted, so swallowing it would silently drop data.
            }
            else -> ctx.fireExceptionCaught(cause)
        }
    }

    override fun handlerRemoved(ctx: ChannelHandlerContext) {
        // Netty removes every handler when a closed stream is deregistered, but a closed stream
        // keeps reading its input until it ends (since Netty 4.2.20), and a reset found while doing
        // so is fired into the empty pipeline, where Netty logs it as an unhandled exception. So
        // during that teardown leave a handler behind to drop it.
        //
        // This relies on a Netty internal: DefaultChannelPipeline.destroyDown() removes handlers
        // walking from the tail towards the head and doesn't re-read tail.prev, so a handler added
        // at the end during the walk is never visited and stays. QuicStreamResetAfterLocalCloseTest
        // fails if that changes.
        val channel = ctx.channel()
        if (!channel.isOpen && !channel.isRegistered) {
            ctx.pipeline().addLast(ClosedStreamExceptionHandler)
        }
    }

    /**
     * Handles exceptions fired on a stream after it was closed and its handlers were removed. A
     * reset is expected there, as whatever was left to read is discarded anyway. Anything else
     * (e.g. a flow control violation found while draining the input) is still worth a warning.
     */
    @ChannelHandler.Sharable
    private object ClosedStreamExceptionHandler : ChannelInboundHandlerAdapter() {
        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            if (cause is QuicStreamResetException) {
                logger.debug("Closed QUIC stream {} was reset by the remote peer", ctx.channel(), cause)
            } else {
                logger.warn("Exception on closed QUIC stream {}", ctx.channel(), cause)
            }
        }
    }
}
