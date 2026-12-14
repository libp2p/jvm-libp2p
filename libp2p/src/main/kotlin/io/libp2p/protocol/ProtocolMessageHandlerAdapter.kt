package io.libp2p.protocol

import io.libp2p.core.Stream
import io.libp2p.etc.util.netty.mux.RemoteWriteClosed
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.util.IllegalReferenceCountException
import io.netty.util.ReferenceCounted

/**
 * Delivers inbound messages to a [ProtocolMessageHandler]. A [ReferenceCounted] message is released
 * after [ProtocolMessageHandler.onMessage] returns, unless the handler changed its reference count:
 * see there for what that means for handlers.
 */
class ProtocolMessageHandlerAdapter<TMessage>(
    private val stream: Stream,
    private val pmh: ProtocolMessageHandler<TMessage>
) : SimpleChannelInboundHandler<Any>() {
    override fun channelActive(ctx: ChannelHandlerContext) {
        pmh.onActivated(stream)
    }

    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        if (!acceptInboundMessage(msg)) {
            ctx.fireChannelRead(msg)
            return
        }
        if (msg !is ReferenceCounted) {
            channelRead0(ctx, msg)
            return
        }
        // Hold an extra reference while the handler runs, so the message can't be freed (e.g. by a
        // write that completes right away) and its object reused by another buffer before we read
        // the reference count again: we would then release someone else's buffer.
        val refCntWhileHandled = try {
            msg.retain().refCnt()
        } catch (e: IllegalReferenceCountException) {
            // The message was released already, or its count is at the maximum (both upstream bugs).
            // Report it instead of delivering it, and release our reference if it's still live.
            if (msg.refCnt() > 0) {
                runCatching { msg.release() }.exceptionOrNull()?.let { e.addSuppressed(it) }
            }
            throw e
        }
        val failure = runCatching { channelRead0(ctx, msg) }.exceptionOrNull()
        val cleanupFailure = runCatching {
            val unchanged = msg.refCnt() == refCntWhileHandled
            msg.release()
            if (unchanged) {
                msg.release()
            }
        }.exceptionOrNull()
        if (failure != null) {
            cleanupFailure?.let { failure.addSuppressed(it) }
            throw failure
        }
        cleanupFailure?.let { throw it }
    }

    override fun channelRead0(ctx: ChannelHandlerContext?, msg: Any) {
        @Suppress("UNCHECKED_CAST")
        pmh.onMessage(stream, msg as TMessage)
    }

    override fun channelUnregistered(ctx: ChannelHandlerContext?) {
        pmh.onClosed(stream)
    }

    override fun exceptionCaught(ctx: ChannelHandlerContext?, cause: Throwable?) {
        pmh.onException(cause)
    }

    override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
        if (evt == RemoteWriteClosed) {
            pmh.onReadClosed(stream)
        }
        super.userEventTriggered(ctx, evt)
    }
}
