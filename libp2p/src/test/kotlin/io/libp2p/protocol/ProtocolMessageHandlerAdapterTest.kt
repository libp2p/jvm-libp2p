package io.libp2p.protocol

import io.libp2p.core.Stream
import io.mockk.every
import io.mockk.mockk
import io.netty.buffer.ByteBuf
import io.netty.buffer.UnpooledByteBufAllocator
import io.netty.buffer.UnpooledHeapByteBuf
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.util.IllegalReferenceCountException
import org.assertj.core.api.Assertions.assertThat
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

    private fun handler(onMessage: (ByteBuf) -> Unit) = ProtocolMessageHandlerAdapter(
        mockk<Stream>(relaxed = true),
        object : ProtocolMessageHandler<ByteBuf> {
            override fun onMessage(stream: Stream, msg: ByteBuf) = onMessage(msg)
        }
    )

    @Test
    fun `releases a message the handler did not take`() {
        val msg = PooledLikeBuffer()

        EmbeddedChannel(handler { }).writeInbound(msg)

        assertThat(msg.refCnt()).isEqualTo(0)
    }

    @Test
    fun `does not release a message the handler released`() {
        val msg = PooledLikeBuffer()

        EmbeddedChannel(handler { it.release() }).writeInbound(msg)

        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.inPool).isTrue()
    }

    @Test
    fun `does not release a message the handler kept a reference to`() {
        val msg = PooledLikeBuffer()
        val kept = mutableListOf<ByteBuf>()

        EmbeddedChannel(handler { kept += it.retain() }).writeInbound(msg)

        assertThat(msg.refCnt()).isEqualTo(1)
    }

    @Test
    fun `keeps a message alive while the handler runs, so it can't be reused by another buffer`() {
        // E.g. the handler writes the message, the write completes and releases it, and the next
        // allocation on this thread would reuse the buffer object. The adapter's reference must keep
        // it alive, or the adapter could release the new owner's reference afterwards.
        val msg = PooledLikeBuffer()
        var reallocated = false

        EmbeddedChannel(
            handler {
                it.release()
                reallocated = msg.reallocate()
            }
        ).writeInbound(msg)

        assertThat(reallocated).describedAs("buffer reused while the handler ran").isFalse()
        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.inPool).isTrue()
    }

    @Test
    fun `ping responder echo is released once by a write that completes right away`() {
        val msg = PooledLikeBuffer()
        val stream = mockk<Stream>(relaxed = true)
        every { stream.writeAndFlush(any()) } answers { firstArg<ByteBuf>().release() }

        EmbeddedChannel(ProtocolMessageHandlerAdapter(stream, PingProtocol().PingResponder())).writeInbound(msg)

        assertThat(msg.refCnt()).isEqualTo(0)
        assertThat(msg.inPool).isTrue()
    }

    @Test
    fun `ping responder keeps its echo alive until a deferred write releases it`() {
        val msg = PooledLikeBuffer()
        val pendingWrites = mutableListOf<ByteBuf>()
        val stream = mockk<Stream>(relaxed = true)
        every { stream.writeAndFlush(any()) } answers { pendingWrites += firstArg<ByteBuf>() }
        val responder = PingProtocol().PingResponder()

        EmbeddedChannel(ProtocolMessageHandlerAdapter(stream, responder)).writeInbound(msg)

        assertThat(pendingWrites).containsExactly(msg)
        assertThat(msg.refCnt()).describedAs("reference owned by the pending write").isEqualTo(1)
        pendingWrites.single().release()
        assertThat(msg.inPool).isTrue()
    }

    @Test
    fun `delivers a message that is not reference counted`() {
        val received = mutableListOf<String>()
        val adapter = ProtocolMessageHandlerAdapter(
            mockk<Stream>(relaxed = true),
            object : ProtocolMessageHandler<String> {
                override fun onMessage(stream: Stream, msg: String) {
                    received += msg
                }
            }
        )

        EmbeddedChannel(adapter).writeInbound("hello")

        assertThat(received).containsExactly("hello")
    }

    @Test
    fun `reports a message that was released already instead of delivering it`() {
        val msg = PooledLikeBuffer()
        msg.release()
        val delivered = mutableListOf<ByteBuf>()
        val exceptions = mutableListOf<Throwable?>()
        val adapter = ProtocolMessageHandlerAdapter(
            mockk<Stream>(relaxed = true),
            object : ProtocolMessageHandler<ByteBuf> {
                override fun onMessage(stream: Stream, msg: ByteBuf) {
                    delivered += msg
                }

                override fun onException(cause: Throwable?) {
                    exceptions += cause
                }
            }
        )

        EmbeddedChannel(adapter).writeInbound(msg)

        assertThat(delivered).isEmpty()
        assertThat(exceptions).singleElement().isInstanceOf(IllegalReferenceCountException::class.java)
    }
}
