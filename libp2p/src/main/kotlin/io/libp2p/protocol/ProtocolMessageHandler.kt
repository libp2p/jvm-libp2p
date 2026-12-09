package io.libp2p.protocol

import io.libp2p.core.Stream

interface ProtocolMessageHandler<TMessage> {
    fun onActivated(stream: Stream) = Unit

    /**
     * Called for every inbound message.
     *
     * If [msg] is [io.netty.util.ReferenceCounted] (e.g. a [io.netty.buffer.ByteBuf]), it is released
     * after this method returns (or throws), unless this method changed its reference count. In that
     * case this method owns the reference it was given. The count seen here includes a reference the
     * caller holds while this method runs, so don't base releases on the count: never release more
     * than the reference you were given plus the ones you retained yourself.
     * [io.netty.buffer.ByteBuf.retainedSlice] and [io.netty.buffer.ByteBuf.retainedDuplicate] raise the
     * same count, so they count as a change too.
     *
     * The change is all the caller sees: a retain followed by a write that completed before returning
     * looks like no change, while the same write completing later does not. So to write a message on,
     * either:
     * - write a copy of it, or
     * - retain it, write it, and release it in the write's completion listener.
     *
     * This only works if every release of the message happens on the calling thread while this method
     * runs, or after it returned. A write on another event loop may release it while the caller
     * compares the counts, so write a copy in that case.
     */
    fun onMessage(stream: Stream, msg: TMessage) = Unit

    fun onClosed(stream: Stream) = Unit
    fun onReadClosed(stream: Stream) = Unit
    fun onException(cause: Throwable?) = Unit
}
