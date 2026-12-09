package io.libp2p.transport.quic

import io.libp2p.core.crypto.KeyType
import io.libp2p.core.dsl.HostBuilder
import io.libp2p.core.multiformats.Protocol
import io.libp2p.etc.types.hasCauseOfType
import io.libp2p.tools.TestLogAppender
import io.netty.handler.codec.quic.QuicException
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.core.LogEvent
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/**
 * A well-formed QUIC v1 Initial that the server cannot decrypt (e.g. a late retransmission for a
 * connection the server already dropped, or scanner traffic) makes quiche fail with
 * QUICHE_ERR_CRYPTO_FAIL before any handshake progress. That is per-packet noise, not a local
 * fault, so it must not be logged at ERROR.
 */
class QuicHandshakeErrorLoggingTest {

    private val quicLoggers = setOf(
        QuicTransport::class.java.name,
        QuicConnectionExceptionHandler::class.java.name
    )

    @Test
    fun `undecryptable inbound Initial is logged at debug, not error`() {
        val loggerName = QuicConnectionExceptionHandler::class.java.name
        withLogLevel(loggerName, Level.DEBUG) {
            val host = HostBuilder()
                .keyType(KeyType.ED25519)
                .secureTransport(QuicTransport::ECDSA)
                .listen("/ip4/127.0.0.1/udp/0/quic-v1")
                .build()
            host.start().get(5, TimeUnit.SECONDS)
            try {
                val port = host.listenAddresses().single().getFirstComponent(Protocol.UDP)!!.stringValue!!.toInt()
                TestLogAppender().install().use { logs ->
                    DatagramSocket().use { socket ->
                        val pkt = undecryptableInitial()
                        socket.send(DatagramPacket(pkt, pkt.size, InetAddress.getLoopbackAddress(), port))
                    }

                    val quicFailure = awaitEvent(logs, 5_000) {
                        it.loggerName == loggerName && it.thrown?.hasCauseOfType(QuicException::class) == true
                    }

                    assertThat(quicFailure).describedAs("QUIC failure was logged").isNotNull
                    assertThat(quicFailure!!.level).isEqualTo(Level.DEBUG)
                    assertThat(quicFailure.thrown.toString()).contains("QUICHE_ERR_CRYPTO_FAIL")
                    // An ERROR for the same packet could be logged just after the DEBUG event, so give
                    // it a short window to show up.
                    val quicError = awaitEvent(logs, 300) { it.loggerName in quicLoggers && it.level == Level.ERROR }
                    assertThat(quicError).describedAs("ERROR logged by a QUIC logger").isNull()
                }
            } finally {
                host.stop().get(5, TimeUnit.SECONDS)
            }
        }
    }

    private fun awaitEvent(logs: TestLogAppender, timeoutMillis: Long, predicate: (LogEvent) -> Boolean): LogEvent? {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (true) {
            logs.logs.firstOrNull(predicate)?.let { return it }
            if (System.currentTimeMillis() >= deadline) return null
            Thread.sleep(20)
        }
    }

    /**
     * A syntactically valid QUIC v1 Initial (RFC 9000 §17.2.2) with no token and an all-zero
     * payload. Servers drop Initials smaller than 1200 bytes, so the datagram is padded to that.
     */
    private fun undecryptableInitial(): ByteArray {
        val pkt = ByteArray(1200)
        val headerLen = 1 + 4 + 1 + 8 + 1 + 8 + 1 + 2
        ByteBuffer.wrap(pkt)
            .put(0xC3.toByte()) // long header, type = Initial, 4-byte packet number
            .putInt(1) // version 1
            .put(8).put(ByteArray(8) { 1 }) // DCID
            .put(8).put(ByteArray(8) { 2 }) // SCID
            .put(0) // token length
            .putShort((0x4000 or (pkt.size - headerLen)).toShort()) // 2-byte varint: remaining length
        return pkt
    }
}
