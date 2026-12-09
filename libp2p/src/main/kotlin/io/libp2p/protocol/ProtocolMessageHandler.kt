package io.libp2p.protocol

import io.libp2p.core.Stream

interface ProtocolMessageHandler<TMessage> {
    fun onActivated(stream: Stream) = Unit

    /**
     * Called for every inbound message.
     *
     * If [msg] is [io.netty.util.ReferenceCounted] (e.g. a [io.netty.buffer.ByteBuf]), it is released
     * after this method returns, unless this method changed its reference count. The change is all
     * the caller sees: a retain followed by a write that completed before returning looks like no
     * change, while the same write completing later does not. So to write a message on, write a copy
     * of it, or retain it and own all its references consistently whenever the write completes.
     */
    fun onMessage(stream: Stream, msg: TMessage) = Unit

    fun onClosed(stream: Stream) = Unit
    fun onReadClosed(stream: Stream) = Unit
    fun onException(cause: Throwable?) = Unit
}
