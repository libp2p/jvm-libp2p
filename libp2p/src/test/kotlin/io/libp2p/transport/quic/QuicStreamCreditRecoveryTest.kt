package io.libp2p.transport.quic

import io.libp2p.core.Host
import io.libp2p.core.Stream
import io.libp2p.core.dsl.host
import io.libp2p.protocol.Ping
import io.libp2p.protocol.PingBinding
import io.libp2p.protocol.PingController
import io.libp2p.protocol.PingProtocol
import io.libp2p.transport.implementation.ConnectionOverNetty
import io.netty.handler.codec.quic.QuicChannel
import io.netty.handler.codec.quic.QuicException
import io.netty.handler.codec.quic.QuicStreamType
import io.netty.handler.codec.quic.QuicTransportError
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * Netty before 4.2.21 consumed a QUIC stream id on every stream open that failed because the peer
 * granted no more stream credit (https://github.com/netty/netty/issues/18310). Once enough ids were
 * burnt past the peer's MAX_STREAMS limit, every later stream open on the connection failed, even
 * after the peer returned the credit.
 */
class QuicStreamCreditRecoveryTest {

    private val streamLimit = 2L
    private val hosts = mutableListOf<Host>()

    @AfterEach
    fun stopHosts() {
        stopAll(hosts)
    }

    @Test
    fun `stream opens recover after the peer's stream credit was exhausted`() {
        val server = startHost(listen = true)
        val client = startHost(listen = false)
        val connection = client.network.connect(server.peerId, server.listenAddresses().single())
            .get(10, TimeUnit.SECONDS) as ConnectionOverNetty
        val quicChannel = connection.nettyChannel as QuicChannel

        // Use up all the stream credit the server granted
        val streams = (1..streamLimit).map {
            val ping = connection.muxerSession().createStream(Ping())
            ping.controller.get(5, TimeUnit.SECONDS).ping().get(5, TimeUnit.SECONDS)
            ping.stream.get(5, TimeUnit.SECONDS)
        }

        // Opening more streams fails while out of credit
        repeat(5) {
            val error = assertThrows<ExecutionException> {
                connection.muxerSession().createStream(Ping()).stream.get(5, TimeUnit.SECONDS)
            }
            assertThat(error.cause).isInstanceOfSatisfying(QuicException::class.java) {
                assertThat(it.error()).isEqualTo(QuicTransportError.STREAM_LIMIT_ERROR)
            }
        }

        // Free the streams and wait for the server to return the credit (MAX_STREAMS)
        streams.forEach { it.close().get(5, TimeUnit.SECONDS) }
        waitUntil { quicChannel.peerAllowedStreams(QuicStreamType.BIDIRECTIONAL) >= streamLimit }
        assertThat(quicChannel.isActive).describedAs("connection still active").isTrue()

        // Stream opens work again
        repeat(streamLimit.toInt()) {
            val ping = connection.muxerSession().createStream(Ping())
            assertThat(ping.controller.get(5, TimeUnit.SECONDS).ping().get(5, TimeUnit.SECONDS))
                .isGreaterThanOrEqualTo(0)
        }
    }

    private fun startHost(listen: Boolean): Host {
        val host = host {
            secureTransports {
                add { key, protocols ->
                    QuicTransport.ECDSA(key, protocols, QuicConfig(maxStreamsBidirectional = streamLimit))
                }
            }
            protocols { +ClosingPing() }
            if (listen) network { listen("/ip4/127.0.0.1/udp/0/quic-v1") }
        }
        hosts += host
        host.start().get(5, TimeUnit.SECONDS)
        return host
    }

    /** Ping whose responder closes its side once the initiator closed, so the stream is freed. */
    private class ClosingPing : PingBinding(ClosingPingProtocol())

    private class ClosingPingProtocol : PingProtocol() {
        override fun onStartResponder(stream: Stream): CompletableFuture<PingController> {
            val handler = object : PingResponder() {
                override fun onReadClosed(stream: Stream) {
                    stream.close()
                }
            }
            stream.pushHandler(handler)
            return CompletableFuture.completedFuture(handler)
        }
    }
}
