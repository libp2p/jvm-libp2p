package io.libp2p.protocol

import io.libp2p.core.Stream
import io.libp2p.tools.EchoProtocol
import io.mockk.every
import io.mockk.mockk
import io.netty.buffer.ByteBuf
import io.netty.buffer.UnpooledByteBufAllocator
import io.netty.buffer.UnpooledHeapByteBuf
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.util.AbstractReferenceCounted
import io.netty.util.IllegalReferenceCountException
import io.netty.util.ReferenceCounted
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class ProtocolMessageHandlerAdapterTest {

    /**
     * A buffer that behaves like a pooled one: once its last reference is released it goes back to
     * the pool, and the next allocation may hand the very same object to a new owner.
     */
    private class PooledLikeBuffer : UnpooledHeapByteBuf(UnpooledByteBufAllocator.DEFAULT, 16, 16) {
        var inPool = false

        override fun deallocate() {
            inPool = true
        }

        /** Allocates this buffer again, if it went back to the pool. */
        fun reallocate(): Boolean {
            if (!inPool) return false
            inPool = false
            setRefCnt(1)
            return true
        }
    }

    /** Records the exceptions the adapter reports to the handler. */
    private val exceptions = mutableListOf<Throwable?>()

    private fun <T> adapter(stream: Stream = mockk(relaxed = true), onMessage: (T) -> Unit) =
        ProtocolMessageHandlerAdapter(
            stream,
            object : ProtocolMessageHandler<T> {
                override fun onMessage(stream: Stream, msg: T) = onMessage(msg)

                override fun onException(cause: Throwable?) {
                    exceptions += cause
                }
            }
        )

    /** Wraps a handler to record the exceptions reported to it. */
    private inner class Recording(handler: ProtocolMessageHandler<ByteBuf>) : ProtocolMessageHandler<ByteBuf> by handler {
        override fun onException(cause: Throwable?) {
            exceptions += cause
        }
    }

    private fun pingResponder() = PingProtocol().PingResponder()
    private fun echoResponder() = EchoProtocol().EchoResponder()

    /** Checks that [responder] echoes a copy, which a write completing right away releases. */
    private fun assertEchoesCopyWrittenRightAway(responder: ProtocolMessageHandler<ByteBuf>) {
        val msg = PooledLikeBuffer()
        val written = mutableListOf<ByteBuf>()
        val stream = mockk<Stream>(relaxed = true)
        every { stream.writeAndFlush(any()) } answers { written += firstArg<ByteBuf>().also { it.release() } }

        EmbeddedChannel(ProtocolMessageHandlerAdapter(stream, Recording(responder))).writeInbound(msg)

        assertThat(written.single()).isNotSameAs(msg)
        assertThat(written.single().refCnt()).isEqualTo(0)
        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.inPool).isTrue()
        assertThat(exceptions).isEmpty()
    }

    /** Checks that [responder] echoes a copy, which a write completing later owns. */
    private fun assertEchoesCopyWrittenLater(responder: ProtocolMessageHandler<ByteBuf>) {
        val msg = PooledLikeBuffer()
        val pendingWrites = mutableListOf<ByteBuf>()
        val stream = mockk<Stream>(relaxed = true)
        every { stream.writeAndFlush(any()) } answers { pendingWrites += firstArg<ByteBuf>() }

        EmbeddedChannel(ProtocolMessageHandlerAdapter(stream, Recording(responder))).writeInbound(msg)

        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.inPool).isTrue()
        val pending = pendingWrites.single()
        assertThat(pending).isNotSameAs(msg)
        assertThat(pending.refCnt()).describedAs("reference owned by the pending write").isEqualTo(1)
        assertThat(exceptions).isEmpty()
        pending.release() // the write completes
    }

    @Test
    fun `releases a message the handler did not touch`() {
        val msg = PooledLikeBuffer()

        EmbeddedChannel(adapter<ByteBuf> { }).writeInbound(msg)

        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(exceptions).isEmpty()
    }

    @Test
    fun `does not release a message the handler released`() {
        val msg = PooledLikeBuffer()

        EmbeddedChannel(adapter<ByteBuf> { it.release() }).writeInbound(msg)

        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.inPool).isTrue()
        assertThat(exceptions).isEmpty()
    }

    @Test
    fun `leaves all references to a handler that retained the message`() {
        val msg = PooledLikeBuffer()

        EmbeddedChannel(adapter<ByteBuf> { it.retain() }).writeInbound(msg)

        assertThat(msg.refCnt()).isEqualTo(2)
        assertThat(exceptions).isEmpty()
        msg.release(2) // both references are the handler's now
        assertThat(msg.inPool).isTrue()
    }

    @Test
    fun `keeps a message alive while the handler runs, so it can't be reused by another buffer`() {
        // E.g. the handler writes the message, the write completes and releases it, and the next
        // allocation on this thread would reuse the buffer object. The adapter's reference must keep
        // it alive, or the adapter could release the new owner's reference afterwards.
        val msg = PooledLikeBuffer()
        var reallocated = false

        EmbeddedChannel(
            adapter<ByteBuf> {
                it.release()
                reallocated = msg.reallocate()
            }
        ).writeInbound(msg)

        assertThat(reallocated).describedAs("buffer reused while the handler ran").isFalse()
        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.inPool).isTrue()
        assertThat(exceptions).isEmpty()
    }

    @Test
    fun `retain, write, release in listener balances if encoder and listener both run after returning`() {
        // The pattern of Nabu's HttpProtocol.proxyRequest (v0.9.1-quic): retain the message, write it
        // (the encoder releases it once written), and release it again in the write listener. It only
        // balances for some timings, see the unsafe case below.
        val msg = PooledLikeBuffer()
        val pendingWrites = mutableListOf<ByteBuf>()

        EmbeddedChannel(adapter<ByteBuf> { pendingWrites += it.retain() }).writeInbound(msg)
        val written = pendingWrites.single()
        written.release() // encoder
        written.release() // write listener

        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.inPool).isTrue()
        assertThat(exceptions).isEmpty()
    }

    @Test
    fun `retain, write, release in listener balances if encoder and listener both run before returning`() {
        // Nabu's pattern with a write that completes right away: the encoder and the write listener
        // both release while the handler runs.
        val msg = PooledLikeBuffer()

        EmbeddedChannel(
            adapter<ByteBuf> {
                val written = it.retain()
                written.release() // encoder
                written.release() // write listener
            }
        ).writeInbound(msg)

        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.inPool).isTrue()
        assertThat(exceptions).isEmpty()
    }

    @Test
    fun `UNSAFE retain, write, release in listener double releases if only the encoder runs before returning`() {
        // Documents why this pattern is not supported (see ProtocolMessageHandler.onMessage): the
        // encoder releases the message inside write(), the write promise completes later. The adapter
        // sees no change and releases the message, so the listener's release is one too many. The
        // adapter on develop does the same.
        val msg = PooledLikeBuffer()
        val pendingListeners = mutableListOf<ByteBuf>()

        EmbeddedChannel(
            adapter<ByteBuf> {
                val written = it.retain()
                written.release() // encoder, inside write()
                pendingListeners += written // the listener runs once the promise completes
            }
        ).writeInbound(msg)

        assertThat(msg.refCnt()).isEqualTo(0)
        assertThatThrownBy { pendingListeners.single().release() }
            .isInstanceOf(IllegalReferenceCountException::class.java)
    }

    @Test
    fun `reports an exception from the handler and still releases the message it did not touch`() {
        val msg = PooledLikeBuffer()
        val failure = RuntimeException("boom")

        EmbeddedChannel(adapter<ByteBuf> { throw failure }).writeInbound(msg)

        assertThat(exceptions).containsExactly(failure)
        assertThat(failure.suppressed).isEmpty()
        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.inPool).isTrue()
    }

    @Test
    fun `keeps the handler's exception when releasing the message fails as well`() {
        val msg = PooledLikeBuffer()
        val failure = RuntimeException("boom")

        // Releasing more than the handler got makes the adapter's own release fail
        EmbeddedChannel(
            adapter<ByteBuf> {
                it.release(2)
                throw failure
            }
        ).writeInbound(msg)

        assertThat(exceptions).containsExactly(failure)
        assertThat(failure.suppressed).singleElement().isInstanceOf(IllegalReferenceCountException::class.java)
    }

    @Test
    fun `ping responder echoes a copy that a write completing right away releases`() =
        assertEchoesCopyWrittenRightAway(pingResponder())

    @Test
    fun `ping responder echoes a copy that a write completing later owns`() =
        assertEchoesCopyWrittenLater(pingResponder())

    @Test
    fun `echo responder echoes a copy that a write completing right away releases`() =
        assertEchoesCopyWrittenRightAway(echoResponder())

    @Test
    fun `echo responder echoes a copy that a write completing later owns`() =
        assertEchoesCopyWrittenLater(echoResponder())

    @Test
    fun `delivers a message that is not reference counted`() {
        val received = mutableListOf<String>()

        EmbeddedChannel(adapter<String> { received += it }).writeInbound("hello")

        assertThat(received).containsExactly("hello")
        assertThat(exceptions).isEmpty()
    }

    @Test
    fun `reports a message that was released already instead of delivering it`() {
        val msg = PooledLikeBuffer()
        msg.release()
        val delivered = mutableListOf<ByteBuf>()

        EmbeddedChannel(adapter<ByteBuf> { delivered += it }).writeInbound(msg)

        assertThat(delivered).isEmpty()
        assertThat(exceptions).singleElement().isInstanceOf(IllegalReferenceCountException::class.java)
    }

    @Test
    fun `reports a live message it can't retain and releases it instead of delivering it`() {
        // E.g. a buffer whose count is at the maximum already
        val msg = object : AbstractReferenceCounted() {
            var deallocated = false

            override fun retain(): ReferenceCounted = throw IllegalReferenceCountException(Int.MAX_VALUE, 1)

            override fun deallocate() {
                deallocated = true
            }

            override fun touch(hint: Any?): ReferenceCounted = this
        }
        val delivered = mutableListOf<ReferenceCounted>()

        EmbeddedChannel(adapter<ReferenceCounted> { delivered += it }).writeInbound(msg)

        assertThat(delivered).isEmpty()
        assertThat(exceptions).singleElement().isInstanceOf(IllegalReferenceCountException::class.java)
        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.deallocated).isTrue()
    }
}
