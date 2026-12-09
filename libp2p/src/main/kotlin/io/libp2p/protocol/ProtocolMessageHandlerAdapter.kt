package io.libp2p.protocol

import io.libp2p.core.Stream
import io.libp2p.etc.util.netty.mux.RemoteWriteClosed
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.util.ReferenceCounted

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
        // The handler may release the message itself, e.g. by writing it. Hold an extra reference
        // while it runs, so the message can't be freed and its object reused by another buffer
        // before we compared the reference count: that would make us release someone else's buffer.
        val refCnt = msg.retain().refCnt()
        try {
            channelRead0(ctx, msg)
        } finally {
            val releasedByHandler = msg.refCnt() < refCnt
            msg.release()
            if (!releasedByHandler) {
                msg.release()
            }
        }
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
