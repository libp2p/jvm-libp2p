package io.libp2p.pubsub.gossip

import io.libp2p.core.Host
import io.libp2p.core.dsl.HostBuilder
import io.libp2p.etc.util.P2PService.PeerHandler
import io.libp2p.pubsub.gossip.builders.GossipRouterBuilder
import io.libp2p.transport.quic.QuicTransport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/**
 * Closing a QUIC stream only sends a FIN, which the remote sees as a half-close of the stream.
 */
class GossipQuicStreamCloseTest {

    private val router1 = GossipRouterBuilder().build()
    private val router2 = GossipRouterBuilder().build()
    private val host1 = newHost(Gossip(router1))
    private val host2 = newHost(Gossip(router2))

    private fun newHost(gossip: Gossip): Host =
        HostBuilder()
            .secureTransport(QuicTransport::ECDSA)
            .protocol(gossip)
            .listen("/ip4/127.0.0.1/udp/0/quic-v1")
            .build()

    @AfterEach
    fun stopHosts() = stopAll(host1, host2)

    @Test
    fun `gossip recovers from the remote closing its streams to us`() {
        host1.start().get(5, TimeUnit.SECONDS)
        host2.start().get(5, TimeUnit.SECONDS)
        host1.network.connect(host2.peerId, host2.listenAddresses()[0]).get(10, TimeUnit.SECONDS)
        waitFor { recovered(router1, null) && recovered(router2, null) }
        val stalePeer1 = peer(router1)
        val stalePeer2 = peer(router2)

        // host2 drops host1, closing both of host1's streams, which host1 only sees half-closed
        router2.submitOnEventThread { stalePeer2.getOutboundHandler()!!.stream.close() }.get(5, TimeUnit.SECONDS)

        waitFor { recovered(router1, stalePeer1) && recovered(router2, stalePeer2) }
    }

    private fun peer(router: GossipRouter): PeerHandler = router.submitOnEventThread { router.peers.single() }.join()

    /** The router has a single peer with both streams open, other than [stalePeer] */
    private fun recovered(router: GossipRouter, stalePeer: PeerHandler?) = router.submitOnEventThread {
        val peer = router.peers.singleOrNull()
        val streams = listOfNotNull(peer?.getInboundHandler(), peer?.getOutboundHandler())
        peer != null && peer !== stalePeer && streams.size == 2 && streams.none { it.stream.closeFuture().isDone }
    }.join()
}
