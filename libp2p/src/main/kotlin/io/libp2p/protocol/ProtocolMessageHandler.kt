package io.libp2p.protocol

import io.libp2p.core.Stream

interface ProtocolMessageHandler<TMessage> {
    fun onActivated(stream: Stream) = Unit

    /**
     * Called for every inbound message.
     *
     * If [msg] is [io.netty.util.ReferenceCounted] (e.g. a [io.netty.buffer.ByteBuf]), it is released
     * after this method returns (or throws), unless this method changed its reference count. In that
     * case this method owns the reference it was given. [io.netty.buffer.ByteBuf.retainedSlice] and
     * [io.netty.buffer.ByteBuf.retainedDuplicate] raise the same count, so they count as a change too.
     *
     * The caller holds an extra reference while this method runs, so the count seen here is one
     * higher than the references you got, and the message is not freed before this method returns:
     * a release here returns `false` even if it drops the last of your references. Don't base
     * releases on the count or on what `release()` returns, and never release more than the
     * reference you were given plus the ones you retained yourself.
     *
     * The change is all the caller sees, so to write a message on, write an independent copy of it
     * (e.g. [io.netty.buffer.ByteBuf.copy]). Retaining it, writing it and releasing it in the write's
     * completion listener is not safe: an encoder may release the message inside `write()`, before
     * this method returns, while the listener runs later. The caller then sees no change and releases
     * the message, and the listener releases it once more.
     *
     * The rule also assumes every release of the message happens on the calling thread while this
     * method runs, or after it returned. A write on another event loop may release it while the
     * caller compares the counts: another reason to write a copy.
     */
    fun onMessage(stream: Stream, msg: TMessage) = Unit

    fun onClosed(stream: Stream) = Unit
    fun onReadClosed(stream: Stream) = Unit
    fun onException(cause: Throwable?) = Unit
}
