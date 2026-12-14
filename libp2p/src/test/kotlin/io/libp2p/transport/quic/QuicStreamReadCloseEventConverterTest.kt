package io.libp2p.transport.quic

import io.libp2p.tools.TestLogAppender
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.channel.socket.ChannelOutputShutdownException
import io.netty.handler.codec.quic.QuicStreamResetException
import org.apache.logging.log4j.Level
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class QuicStreamReadCloseEventConverterTest {

    /** Records exceptions that reach application handlers (i.e. were not swallowed by the converter). */
    private class CapturingHandler : ChannelInboundHandlerAdapter() {
        val caught = mutableListOf<Throwable>()
        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            caught.add(cause)
        }
    }

    private fun channelWithConverter(): Pair<EmbeddedChannel, CapturingHandler> {
        val capturing = CapturingHandler()
        // Converter first (as QuicStream installs it), application handler after it.
        val channel = EmbeddedChannel(QuicStreamReadCloseEventConverter(), capturing)
        return channel to capturing
    }

    @Test
    fun `swallows STOP_SENDING ChannelOutputShutdownException without surfacing it or closing the stream`() {
        val (channel, capturing) = channelWithConverter()

        channel.pipeline().fireExceptionCaught(ChannelOutputShutdownException("STOP_SENDING frame received"))

        // STOP_SENDING only stops our writes; the read side may still be live, so the stream must
        // stay open and the exception must not reach application handlers.
        assertThat(capturing.caught).isEmpty()
        assertThat(channel.isOpen).isTrue()
    }

    @Test
    fun `propagates a non-STOP_SENDING ChannelOutputShutdownException without swallowing it`() {
        val (channel, capturing) = channelWithConverter()
        // Netty raises this for a local write after the FIN was sent. Unlike STOP_SENDING it means
        // bytes were not accepted, so it must reach application handlers rather than be dropped.
        val finAlreadySent = ChannelOutputShutdownException("Fin was sent already")

        channel.pipeline().fireExceptionCaught(finAlreadySent)

        assertThat(capturing.caught).containsExactly(finAlreadySent)
        assertThat(channel.isOpen).isTrue()
    }

    @Test
    fun `closes the stream quietly on a remote QuicStreamResetException`() {
        val (channel, capturing) = channelWithConverter()

        channel.pipeline().fireExceptionCaught(QuicStreamResetException("reset", 0))

        assertThat(capturing.caught).isEmpty()
        assertThat(channel.isOpen).isFalse()
    }

    @Test
    fun `propagates unrelated exceptions to application handlers`() {
        val (channel, capturing) = channelWithConverter()
        val unrelated = RuntimeException("boom")

        channel.pipeline().fireExceptionCaught(unrelated)

        assertThat(capturing.caught).containsExactly(unrelated)
    }

    @Test
    fun `keeps a handler on a closed stream that drops a reset fired after teardown`() {
        val (channel, _) = channelWithConverter()

        // EmbeddedChannel runs the real deregistration, which removes every handler.
        channel.close().sync()
        assertThat(channel.isRegistered).isFalse()
        assertThat(channel.pipeline().toMap().keys).singleElement().asString().contains("ClosedStreamExceptionHandler")

        TestLogAppender().install().use { logs ->
            channel.pipeline().fireExceptionCaught(QuicStreamResetException("reset", 0))

            // An exception reaching the tail of an EmbeddedChannel is rethrown here
            channel.checkException()
            assertThat(logs.logs.filter { it.level.isMoreSpecificThan(Level.WARN) }).isEmpty()
        }
    }

    @Test
    fun `warns about a non-reset exception fired on a closed stream`() {
        val (channel, _) = channelWithConverter()
        channel.close().sync()

        TestLogAppender().install().use { logs ->
            val unexpected = RuntimeException("flow control violation")
            channel.pipeline().fireExceptionCaught(unexpected)

            channel.checkException()
            val warning = logs.logs.single { it.level == Level.WARN }
            assertThat(warning.loggerName).isEqualTo(QuicStreamReadCloseEventConverter::class.java.name)
            assertThat(warning.thrown).isSameAs(unexpected)
        }
    }

    @Test
    fun `adds no handler when the converter is removed from an open stream`() {
        val (channel, capturing) = channelWithConverter()

        channel.pipeline().remove(QuicStreamReadCloseEventConverter::class.java)

        assertThat(channel.pipeline().toMap().values).containsExactly(capturing)
    }
}
