package io.libp2p.transport.quic

import io.libp2p.core.Host
import io.libp2p.core.Stream
import io.libp2p.core.dsl.host
import io.libp2p.protocol.Ping
import io.libp2p.protocol.PingBinding
import io.libp2p.protocol.PingController
import io.libp2p.protocol.PingProtocol
import io.libp2p.tools.TestLogAppender
import io.libp2p.transport.implementation.ConnectionOverNetty
import io.netty.handler.codec.quic.QuicChannel
import org.apache.logging.log4j.Level
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * A stream closed locally before the remote FIN arrived and then reset by the remote must not
 * surface the reset as an unhandled pipeline exception. Since Netty 4.2.20 a closed QUIC stream
 * keeps reading its input until it ends (https://github.com/netty/netty/pull/17755), and a reset
 * found while doing so is fired into the pipeline after the handlers were removed.
 */
class QuicStreamResetAfterLocalCloseTest {

    private val streamLimit = 1L
    private val hosts = mutableListOf<Host>()
    private val serverStream = CompletableFuture<Stream>()

    @AfterEach
    fun stopHosts() {
        stopAll(hosts)
    }

    @Test
    fun `reset of a locally closed stream is not reported as an unhandled exception`() {
        TestLogAppender().install().use { logs ->
            val server = startHost(listen = true)
            val client = startHost(listen = false)
            val connection = client.network.connect(server.peerId, server.listenAddresses().single())
                .get(10, TimeUnit.SECONDS) as ConnectionOverNetty
            val quicChannel = connection.nettyChannel as QuicChannel

            val ping = connection.muxerSession().createStream(Ping())
            ping.controller.get(5, TimeUnit.SECONDS).ping().get(5, TimeUnit.SECONDS)
            val clientStream = ping.stream.get(5, TimeUnit.SECONDS)
            assertThat(quicChannel.peerAllowedBidiStreams()).isEqualTo(0)

            // Close the stream locally (FIN only), then the server resets its side of it
            clientStream.close().get(5, TimeUnit.SECONDS)
            val serverChannel = (serverStream.get(5, TimeUnit.SECONDS) as QuicStream).quicStreamChannel
            serverChannel.shutdownOutput(RESET_ERROR_CODE).get(5, TimeUnit.SECONDS)

            // The server returns the stream credit once the stream is done on both sides, which
            // means the client processed the reset. Then let both event loops finish their tasks,
            // so nothing logs while the logs are read.
            waitUntil { quicChannel.peerAllowedBidiStreams() >= streamLimit }
            quicChannel.eventLoop().submit {}.get(5, TimeUnit.SECONDS)
            serverChannel.eventLoop().submit {}.get(5, TimeUnit.SECONDS)

            assertThat(logs.logs.filter { it.level.isMoreSpecificThan(Level.WARN) })
                .describedAs("warnings and errors logged")
                .isEmpty()
        }
    }

    private fun startHost(listen: Boolean): Host {
        val host = host {
            secureTransports {
                add { key, protocols ->
                    QuicTransport.ECDSA(key, protocols, QuicConfig(maxStreamsBidirectional = streamLimit))
                }
            }
            protocols { +CapturingPing(serverStream) }
            if (listen) network { listen("/ip4/127.0.0.1/udp/0/quic-v1") }
        }
        hosts += host
        host.start().get(5, TimeUnit.SECONDS)
        return host
    }

    /** Ping that hands its responder stream to the test. */
    private class CapturingPing(streams: CompletableFuture<Stream>) : PingBinding(CapturingPingProtocol(streams))

    private class CapturingPingProtocol(val streams: CompletableFuture<Stream>) : PingProtocol() {
        override fun onStartResponder(stream: Stream): CompletableFuture<PingController> {
            streams.complete(stream)
            return super.onStartResponder(stream)
        }
    }

    companion object {
        private const val RESET_ERROR_CODE = 42
    }
}
