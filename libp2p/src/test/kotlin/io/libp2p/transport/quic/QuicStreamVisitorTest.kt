package io.libp2p.transport.quic

import io.libp2p.core.ConnectionHandler
import io.libp2p.core.Host
import io.libp2p.core.Stream
import io.libp2p.core.crypto.KeyType
import io.libp2p.core.crypto.generateKeyPair
import io.libp2p.core.dsl.HostBuilder
import io.libp2p.core.multiformats.Multiaddr
import io.libp2p.core.multiformats.Protocol
import io.libp2p.core.multistream.MultistreamProtocolV1
import io.libp2p.protocol.Ping
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * QUIC streams must go through the builder's stream multistream protocol so that
 * host stream visitors and `debug.streamPreHandler` / `debug.streamHandler` handlers see them, like on TCP.
 */
class QuicStreamVisitorTest {

    /** How the [QuicTransport] is registered on the [HostBuilder]. */
    enum class QuicRegistration { SECURE_TRANSPORT, TRANSPORT }

    private class Visited {
        val visitorStreams = CopyOnWriteArrayList<Stream>()
        val debugPreStreams = CopyOnWriteArrayList<Stream>()
        val debugStreams = CopyOnWriteArrayList<Stream>()

        val all get() = listOf(visitorStreams, debugPreStreams, debugStreams)
    }

    private fun buildHost(
        visited: Visited,
        listen: Boolean = false,
        registration: QuicRegistration = QuicRegistration.SECURE_TRANSPORT
    ): Host {
        val b = HostBuilder()
        val key = generateKeyPair(KeyType.ECDSA).first
        when (registration) {
            QuicRegistration.SECURE_TRANSPORT -> b.secureTransport(QuicTransport::ECDSA)
            QuicRegistration.TRANSPORT -> b.transport({ QuicTransport.ECDSA(key, listOf(Ping())) })
        }
        b.protocol(Ping())
            .builderModifier {
                if (registration == QuicRegistration.TRANSPORT) it.identity.factory = { key }
                it.debug.streamPreHandler.addHandler { s -> visited.debugPreStreams += s }
                it.debug.streamHandler.addHandler { s -> visited.debugStreams += s }
            }
        if (listen) b.listen("/ip4/127.0.0.1/udp/0/quic-v1")
        return b.build().also { host -> host.addStreamVisitor { s -> visited.visitorStreams += s } }
    }

    private fun Host.quicListenAddress(): Multiaddr =
        listenAddresses().single { it.has(Protocol.QUICV1) }

    @ParameterizedTest
    @EnumSource(QuicRegistration::class)
    fun `stream visitors and debug stream handlers see QUIC streams in both directions`(registration: QuicRegistration) {
        val clientVisited = Visited()
        val serverVisited = Visited()
        val client = buildHost(clientVisited, registration = registration)
        val server = buildHost(serverVisited, listen = true, registration = registration)
        try {
            client.start().get(5, TimeUnit.SECONDS)
            server.start().get(5, TimeUnit.SECONDS)

            // client -> server: dial path outbound stream, listen path inbound stream
            Ping().dial(client, server.quicListenAddress())
                .controller.get(10, TimeUnit.SECONDS)
                .ping().get(5, TimeUnit.SECONDS)

            clientVisited.all.forEach { streams ->
                assertThat(streams).anyMatch { it.isInitiator }.noneMatch { !it.isInitiator }
            }
            serverVisited.all.forEach { streams ->
                assertThat(streams).anyMatch { !it.isInitiator }.noneMatch { it.isInitiator }
            }

            // server -> client over the same connection: listen path outbound stream, dial path inbound stream
            Ping().dial(server, client.peerId)
                .controller.get(10, TimeUnit.SECONDS)
                .ping().get(5, TimeUnit.SECONDS)

            assertThat(client.network.connections).hasSize(1)
            clientVisited.all.forEach { streams -> assertThat(streams).anyMatch { !it.isInitiator } }
            serverVisited.all.forEach { streams -> assertThat(streams).anyMatch { it.isInitiator } }
        } finally {
            stopAll(listOf(client, server))
        }
    }

    @Test
    fun `outbound stream controller fails when stream setup throws`() {
        val client = buildHost(Visited())
        val server = buildHost(Visited(), listen = true)
        try {
            client.start().get(5, TimeUnit.SECONDS)
            server.start().get(5, TimeUnit.SECONDS)
            val serverAddress = server.quicListenAddress()

            Ping().dial(client, serverAddress)
                .controller.get(10, TimeUnit.SECONDS)
                .ping().get(5, TimeUnit.SECONDS)

            val boom = RuntimeException("boom")
            client.addStreamVisitor { throw boom }

            val promise = Ping().dial(client, serverAddress)

            assertThatThrownBy { promise.controller.get(5, TimeUnit.SECONDS) }
                .isInstanceOf(ExecutionException::class.java)
                .cause().isSameAs(boom)
            assertThatThrownBy { promise.stream.get(5, TimeUnit.SECONDS) }
                .isInstanceOf(ExecutionException::class.java)
                .cause().isSameAs(boom)
        } finally {
            stopAll(listOf(client, server))
        }
    }

    @Test
    fun `streamMultistreamProtocol can't be changed once the transport listens`() {
        val transport = QuicTransport.ECDSA(generateKeyPair(KeyType.ECDSA).first, listOf(Ping()))
        try {
            transport.streamMultistreamProtocol = MultistreamProtocolV1
            transport.listen(Multiaddr("/ip4/127.0.0.1/udp/0/quic-v1"), ConnectionHandler { }, null)
                .get(5, TimeUnit.SECONDS)

            assertThatThrownBy { transport.streamMultistreamProtocol = MultistreamProtocolV1 }
                .isInstanceOf(IllegalStateException::class.java)
        } finally {
            transport.close().get(20, TimeUnit.SECONDS)
        }
    }
}
