package io.libp2p.transport.quic

import io.libp2p.crypto.keys.generateEd25519KeyPair
import io.libp2p.tools.TestLogAppender
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.quic.QuicException
import io.netty.handler.codec.quic.QuicTransportError
import org.apache.logging.log4j.Level
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

/**
 * Drives [QuicTransport.onInboundHandshakeException] in front of [QuicConnectionExceptionHandler],
 * as in the server pipeline. Failures quiche maps to a QUIC transport error are logged at debug;
 * internal quiche errors and non-QUIC failures stay at error.
 */
class QuicInboundHandshakeExceptionTest {

    private val transport = QuicTransport.Ed25519(generateEd25519KeyPair().first, emptyList())
    private val quicLoggers = setOf(
        QuicTransport::class.java.name,
        QuicConnectionExceptionHandler::class.java.name
    )

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `logs handshake failure at the expected level and closes the channel`(
        @Suppress("UNUSED_PARAMETER") description: String,
        cause: Throwable,
        expectedLevel: Level
    ) {
        val downstream = CapturingHandler()
        val channel = EmbeddedChannel(HandshakeHandler(), QuicConnectionExceptionHandler(), downstream)

        val events = withLogLevel(QuicConnectionExceptionHandler::class.java.name, Level.DEBUG) {
            TestLogAppender().install().use { logs ->
                channel.pipeline().fireExceptionCaught(cause)
                channel.runPendingTasks()
                logs.logs.filter { it.loggerName in quicLoggers }
            }
        }

        assertThat(events).hasSize(1)
        assertThat(events.single().level).isEqualTo(expectedLevel)
        assertThat(events.single().thrown).isSameAs(cause)
        assertThat(channel.isOpen).isFalse()
        assertThat(downstream.caught).isEmpty()
        channel.finishAndReleaseAll()
    }

    private inner class HandshakeHandler : ChannelInboundHandlerAdapter() {
        @Deprecated("Deprecated in Java")
        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            transport.onInboundHandshakeException(ctx, cause)
        }
    }

    private class CapturingHandler : ChannelInboundHandlerAdapter() {
        val caught = mutableListOf<Throwable>()

        @Deprecated("Deprecated in Java")
        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            caught += cause
        }
    }

    companion object {
        // The same shapes Netty's Quiche.convertToException produces.
        private val cryptoError = QuicTransportError.valueOf(0x0100)

        @JvmStatic
        fun cases(): List<Arguments> = listOf(
            Arguments.of(
                "internal quiche error (no transport error)",
                // Quiche.convertToException builds this with the package-private (String) constructor.
                QuicException("internal quiche error", null as QuicTransportError?),
                Level.ERROR
            ),
            Arguments.of(
                "CRYPTO_FAIL",
                SSLException(QuicException("$cryptoError: QUICHE_ERR_CRYPTO_FAIL", cryptoError)),
                Level.DEBUG
            ),
            Arguments.of(
                "TLS_FAIL",
                SSLHandshakeException("bad certificate").apply {
                    initCause(QuicException("$cryptoError: QUICHE_ERR_TLS_FAIL", cryptoError))
                },
                Level.DEBUG
            ),
            Arguments.of(
                "transport error",
                QuicException("QUICHE_ERR_INVALID_PACKET", QuicTransportError.PROTOCOL_VIOLATION),
                Level.DEBUG
            ),
            Arguments.of("non-QUIC SSL failure", SSLException("not from quiche"), Level.ERROR),
            Arguments.of("non-QUIC failure", RuntimeException("boom"), Level.ERROR),
            Arguments.of(
                "cause loop with a transport error",
                causeLoop(QuicException("QUICHE_ERR_INVALID_PACKET", QuicTransportError.PROTOCOL_VIOLATION)),
                Level.DEBUG
            ),
            Arguments.of("cause loop without QUIC", causeLoop(RuntimeException("boom")), Level.ERROR)
        )

        /** An SSLException whose causes loop back to it (through initCause) after [inner]. */
        private fun causeLoop(inner: Throwable): Throwable {
            val outer = SSLException("looping")
            val middle = RuntimeException("middle", outer)
            outer.initCause(inner)
            inner.initCause(middle)
            return outer
        }
    }
}
