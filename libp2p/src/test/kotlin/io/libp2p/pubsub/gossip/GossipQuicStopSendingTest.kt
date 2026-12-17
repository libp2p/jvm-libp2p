package io.libp2p.pubsub.gossip

import io.libp2p.core.Host
import io.libp2p.core.dsl.HostBuilder
import io.libp2p.core.pubsub.Subscriber
import io.libp2p.core.pubsub.Topic
import io.libp2p.etc.types.toByteArray
import io.libp2p.etc.types.toByteBuf
import io.libp2p.etc.util.P2PService.PeerHandler
import io.libp2p.pubsub.gossip.builders.GossipRouterBuilder
import io.libp2p.transport.quic.QuicStream
import io.libp2p.transport.quic.QuicTransport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The remote stops reading our outbound gossip stream and keeps the connection. Over QUIC it does
 * so with STOP_SENDING on our stream, a FIN on its own stream, or both. STOP_SENDING alone reaches
 * no handler here: it only fails our writes to the stream.
 */
class GossipQuicStopSendingTest {

    enum class StopReading(val stopSending: Boolean, val fin: Boolean) {
        STOP_SENDING_AND_FIN(true, true),
        STOP_SENDING_ONLY(true, false),
        FIN_ONLY(false, true)
    }

    private val topic = Topic("topic")
    private val router1 = GossipRouterBuilder().build()
    private val router2 = GossipRouterBuilder().build()
    private val gossip1 = Gossip(router1)
    private val gossip2 = Gossip(router2)
    private val host1 = newHost(gossip1)
    private val host2 = newHost(gossip2)
    private val received2 = CopyOnWriteArrayList<String>()

    private fun newHost(gossip: Gossip): Host =
        HostBuilder()
            .secureTransport(QuicTransport::ECDSA)
            .protocol(gossip)
            .listen("/ip4/127.0.0.1/udp/0/quic-v1")
            .build()

    @AfterEach
    fun stopHosts() = stopAll(host1, host2)

    @ParameterizedTest
    @EnumSource(StopReading::class)
    fun `gossip reaches the remote again after it stops reading our stream`(stopReading: StopReading) {
        host1.start().get(5, TimeUnit.SECONDS)
        host2.start().get(5, TimeUnit.SECONDS)
        gossip1.subscribe(Subscriber { }, topic)
        gossip2.subscribe(Subscriber { received2 += String(it.data.toByteArray()) }, topic)
        host1.network.connect(host2.peerId, host2.listenAddresses()[0]).get(10, TimeUnit.SECONDS)
        waitFor { meshed(router1) }
        val publisher = gossip1.createPublisher(null)
        publisher.publish("before".toByteArray().toByteBuf(), topic).get(5, TimeUnit.SECONDS)
        waitFor { "before" in received2 }
        val stalePeer1 = peer(router1)

        val inbound2 = (peer(router2).getInboundHandler()!!.stream as QuicStream).quicStreamChannel
        inbound2.eventLoop().submit {
            if (stopReading.stopSending) inbound2.shutdownInput(0)
            if (stopReading.fin) inbound2.shutdownOutput()
        }.get(5, TimeUnit.SECONDS)

        // STOP_SENDING alone only shows when we write, and the messages written to the stopped
        // stream are lost, so keep publishing until one gets through
        var published = 0
        waitFor {
            publisher.publish("after-${published++}".toByteArray().toByteBuf(), topic)
            received2.any { it.startsWith("after-") }
        }
        // the stopped stream was dropped with its peer, and a stream opened in its place
        assertThat(peer(router1)).isNotSameAs(stalePeer1)
    }

    private fun peer(router: GossipRouter): PeerHandler = router.submitOnEventThread { router.peers.single() }.join()

    /** The router has a single peer, in the mesh of [topic] */
    private fun meshed(router: GossipRouter) = router.submitOnEventThread {
        val peer = router.peers.singleOrNull()
        peer != null && router.mesh[topic.topic]?.contains(peer) == true
    }.join()
}
