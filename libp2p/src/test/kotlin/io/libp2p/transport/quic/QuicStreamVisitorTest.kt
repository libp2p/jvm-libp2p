package io.libp2p.transport.quic

import io.libp2p.core.Host
import io.libp2p.core.Stream
import io.libp2p.core.dsl.HostBuilder
import io.libp2p.core.multiformats.Multiaddr
import io.libp2p.protocol.Ping
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * QUIC streams must go through the builder's stream multistream protocol so that
 * host stream visitors and `debug.streamHandler` handlers see them, like on TCP.
 */
class QuicStreamVisitorTest {

    private class Visited {
        val visitorStreams = CopyOnWriteArrayList<Stream>()
        val debugStreams = CopyOnWriteArrayList<Stream>()
    }

    private fun buildHost(visited: Visited, listen: String? = null): Host {
        val b = HostBuilder()
            .secureTransport(QuicTransport::ECDSA)
            .protocol(Ping())
            .builderModifier { it.debug.streamHandler.addHandler { s -> visited.debugStreams += s } }
        if (listen != null) b.listen(listen)
        return b.build().also { host -> host.addStreamVisitor { s -> visited.visitorStreams += s } }
    }

    @Test
    fun `stream visitors and debug stream handlers see QUIC streams on both sides`() {
        val listenAddress = "/ip4/127.0.0.1/udp/${Random().nextInt(20_000) + 10_000}/quic-v1"
        val clientVisited = Visited()
        val serverVisited = Visited()
        val client = buildHost(clientVisited)
        val server = buildHost(serverVisited, listenAddress)
        try {
            client.start().get(5, TimeUnit.SECONDS)
            server.start().get(5, TimeUnit.SECONDS)

            val ctrl = Ping().dial(client, server.peerId, Multiaddr(listenAddress))
                .controller.get(10, TimeUnit.SECONDS)
            ctrl.ping().get(5, TimeUnit.SECONDS)

            assertThat(clientVisited.visitorStreams).anyMatch { it.isInitiator }
            assertThat(clientVisited.debugStreams).anyMatch { it.isInitiator }
            assertThat(serverVisited.visitorStreams).anyMatch { !it.isInitiator }
            assertThat(serverVisited.debugStreams).anyMatch { !it.isInitiator }
        } finally {
            client.stop().get(5, TimeUnit.SECONDS)
            server.stop().get(5, TimeUnit.SECONDS)
        }
    }
}
