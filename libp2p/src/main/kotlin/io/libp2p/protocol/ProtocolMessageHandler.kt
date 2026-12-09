package io.libp2p.protocol

import io.libp2p.core.Stream

interface ProtocolMessageHandler<TMessage> {
    fun onActivated(stream: Stream) = Unit

    /**
     * Called for every inbound message.
     *
     * If [msg] is [io.netty.util.ReferenceCounted] (e.g. a [io.netty.buffer.ByteBuf]), the reference
     * passed in is owned by the caller and released once this method returns, unless this method
     * released it. So:
     * - to use the message after returning, or to hand it to anything else (a write, a queue,
     *   another thread), [io.netty.util.ReferenceCounted.retain] it first and hand over that
     *   reference;
     * - release a reference only if you consume it, and never release more than you got.
     *
     * Whether the message was released is told by its reference count only, so a message that was
     * retained and handed to a write that completed before returning looks the same as a message
     * that was not touched. That is why everything handed off must be retained: then it doesn't
     * matter when the write completes.
     */
    fun onMessage(stream: Stream, msg: TMessage) = Unit

    fun onClosed(stream: Stream) = Unit
    fun onReadClosed(stream: Stream) = Unit
    fun onException(cause: Throwable?) = Unit
}
