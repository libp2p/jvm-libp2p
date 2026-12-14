package io.libp2p.transport.quic

import io.libp2p.core.crypto.KeyType
import io.libp2p.core.dsl.HostBuilder
import io.libp2p.etc.types.hasCauseOfType
import io.libp2p.tools.TestLogAppender
import io.netty.channel.DefaultChannelPipeline
import io.netty.channel.EventLoop
import io.netty.handler.codec.quic.QuicException
import io.netty.util.concurrent.AbstractScheduledEventExecutor
import io.netty.util.concurrent.SingleThreadEventExecutor
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.core.LogEvent
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.function.BiFunction

/**
 * A well-formed QUIC v1 Initial that the server cannot decrypt (e.g. a late retransmission for a
 * connection the server already dropped, or scanner traffic) makes quiche fail with
 * QUICHE_ERR_CRYPTO_FAIL before any handshake progress. That is per-packet noise, not a local
 * fault, so it must not be logged at WARN or ERROR, nor reach the Netty pipeline tail.
 */
class QuicHandshakeErrorLoggingTest {

    @Test
    fun `undecryptable inbound Initial is logged at debug, with no warning or error`() {
        val loggerName = QuicConnectionExceptionHandler::class.java.name
        withLogLevel(loggerName, Level.DEBUG) {
            var transport: QuicTransport? = null
            val host = HostBuilder()
                .keyType(KeyType.ED25519)
                .secureTransport(
                    BiFunction { key, protocols -> QuicTransport.ECDSA(key, protocols).also { transport = it } }
                )
                .listen("/ip4/127.0.0.1/udp/0/quic-v1")
                .build()
            host.start().get(5, TimeUnit.SECONDS)
            TestLogAppender().install().use { logs ->
                val listener = transport!!.listenerChannelsByFamily.getValue(AddressFamily.IPV4)
                try {
                    DatagramSocket().use { socket ->
                        val pkt = undecryptableInitial()
                        socket.send(DatagramPacket(pkt, pkt.size, listener.localAddress()))
                    }

                    val quicFailure = awaitEvent(logs, 5_000) {
                        it.loggerName == loggerName && it.thrown?.hasCauseOfType(QuicException::class) == true
                    }

                    assertThat(quicFailure).describedAs("QUIC failure was logged").isNotNull
                    assertThat(quicFailure!!.level).isEqualTo(Level.DEBUG)
                    assertThat(quicFailure.thrown.toString()).contains("QUICHE_ERR_CRYPTO_FAIL")
                    // The server-side QUIC channel lives on the listener's event loop, and the
                    // failure is handled and the channel closed there, including anything that
                    // closing schedules to run later.
                    awaitIdle(listener.eventLoop())
                } finally {
                    host.stop().get(5, TimeUnit.SECONDS)
                }

                // Keep capturing until the host has stopped, so anything logged while the listener
                // closes is checked too.
                assertThat(listener.eventLoop().isTerminated).describedAs("listener event loop terminated").isTrue()
                assertThat(logs.logs.filter(::isQuicOrPipelineTailWarning))
                    .describedAs("WARN or ERROR from QUIC or from the Netty pipeline tail")
                    .isEmpty()
            }
        }
    }

    private fun isQuicOrPipelineTailWarning(event: LogEvent): Boolean =
        event.level.isMoreSpecificThan(Level.WARN) &&
            (
                event.loggerName.startsWith("io.libp2p.transport.quic.") ||
                    event.loggerName.startsWith("io.netty.handler.codec.quic.") ||
                    // Logs "An exceptionCaught() event was fired, and it reached at the tail of the pipeline".
                    event.loggerName == DefaultChannelPipeline::class.java.name
                )

    private fun awaitEvent(logs: TestLogAppender, timeoutMillis: Long, predicate: (LogEvent) -> Boolean): LogEvent? {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (true) {
            logs.logs.firstOrNull(predicate)?.let { return it }
            if (System.currentTimeMillis() >= deadline) return null
            Thread.sleep(20)
        }
    }

    /**
     * Waits until [eventLoop] has no task queued or scheduled. pendingTasks() alone misses tasks
     * scheduled with a delay, and Netty cancels those at shutdown instead of running them, so
     * stopping the host before they ran would hide anything they log.
     */
    private fun awaitIdle(eventLoop: EventLoop) {
        val loop = eventLoop as SingleThreadEventExecutor
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (loop.submit<Boolean> { loop.pendingTasks() > 0 || nextScheduledTaskNano(loop) >= 0 }.get(5, TimeUnit.SECONDS)) {
            assertThat(System.nanoTime()).describedAs("event loop still busy").isLessThan(deadline)
            Thread.sleep(10)
        }
    }

    /** Nanoseconds until the next scheduled task of [loop] is due, or -1 if none is scheduled. Netty keeps this protected. */
    private fun nextScheduledTaskNano(loop: SingleThreadEventExecutor): Long =
        AbstractScheduledEventExecutor::class.java.getDeclaredMethod("nextScheduledTaskNano")
            .apply { isAccessible = true }
            .invoke(loop) as Long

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
