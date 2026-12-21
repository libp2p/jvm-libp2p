package io.libp2p.pubsub.gossip

import io.libp2p.core.Connection
import io.libp2p.core.Host
import io.libp2p.core.Stream
import io.libp2p.core.dsl.host
import io.libp2p.core.mux.StreamMuxerProtocol
import io.libp2p.core.pubsub.MessageApi
import io.libp2p.core.pubsub.Subscriber
import io.libp2p.core.pubsub.Topic
import io.libp2p.etc.types.toByteArray
import io.libp2p.etc.types.toByteBuf
import io.libp2p.etc.util.P2PService
import io.libp2p.etc.util.P2PService.PeerHandler
import io.libp2p.pubsub.gossip.builders.GossipRouterBuilder
import io.libp2p.security.noise.NoiseXXSecureChannel
import io.libp2p.transport.implementation.P2PChannelOverNetty
import io.libp2p.transport.tcp.TcpTransport
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.util.ReferenceCountUtil
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * libp2p allows several connections to the same peer, most commonly when both peers dial each other
 * at the same time, while gossipsub keeps a single outbound stream per peer id.
 *
 * See https://github.com/libp2p/jvm-libp2p/issues/526
 */
class GossipMultipleConnectionsTest {

    private val topic = Topic("topic")

    private val router1 = GossipRouterBuilder().build()
    private val router2 = GossipRouterBuilder().build()
    private val gossip1 = Gossip(router1)
    private val gossip2 = Gossip(router2)

    private val host1 = newHost(gossip1)
    private val host2 = newHost(gossip2)

    private val host2Address get() = host2.listenAddresses()[0]

    private fun newHost(gossip: Gossip): Host = host {
        identity { random() }
        transports { add(::TcpTransport) }
        network { listen("/ip4/127.0.0.1/tcp/0") }
        secureChannels { add(::NoiseXXSecureChannel) }
        muxers { +StreamMuxerProtocol.Mplex }
        protocols { +gossip }
    }

    @BeforeEach
    fun startHosts() {
        host1.start().get(5, TimeUnit.SECONDS)
        host2.start().get(5, TimeUnit.SECONDS)
    }

    @AfterEach
    fun stopHosts() = stopAll(host1, host2)

    @Test
    fun `gossip survives closing the connection its stream was opened on`() {
        val messages = CopyOnWriteArrayList<MessageApi>()
        gossip1.subscribe(Subscriber { }, topic)
        gossip2.subscribe(Subscriber { messages += it }, topic)

        val connections = listOf(
            host1.network.connect(host2.peerId, host2Address).get(10, TimeUnit.SECONDS),
            dialAdditionalConnection()
        )

        waitFor { gossipConnected(router1) && gossipConnected(router2) }

        // Closing the connection which carries our outbound stream leaves us without one while we
        // are still connected to the peer via the other connection.
        val stalePeer1 = peer(router1)
        val stalePeer2 = peer(router2)
        val streamConnection = router1.submitOnEventThread { stalePeer1.getOutboundHandler()!!.stream.connection }.join()
        val remainingConnection = connections.first { it !== streamConnection }
        streamConnection.close().get(5, TimeUnit.SECONDS)
        assertThat(remainingConnection.closeFuture()).isNotDone

        // The peer handlers are rebuilt over the remaining connection. Wait for the new ones to be
        // grafted, as the stale ones may still look connected and meshed for a while.
        waitFor { recovered(router1, stalePeer1) && recovered(router2, stalePeer2) }

        val msgBytes = ByteArray(32) { 0xab.toByte() }
        gossip1.createPublisher(null).publish(msgBytes.toByteBuf(), topic).get(10, TimeUnit.SECONDS)

        waitFor { messages.isNotEmpty() }
        assertThat(messages).hasSize(1).allMatch { it.data.toByteArray().contentEquals(msgBytes) }
    }

    @Test
    fun `gossip survives closing the connection its stream is being negotiated on`() {
        // Holds the negotiation of the first stream host1 opens to host2 by dropping what it reads
        val heldStream = CompletableFuture<Stream>()
        host2.addStreamVisitor { stream ->
            if (!stream.isInitiator && heldStream.complete(stream)) {
                stream.pushHandler(DropInbound())
            }
        }

        val streamConnection = host1.network.connect(host2.peerId, host2Address).get(10, TimeUnit.SECONDS)
        val remainingConnection = dialAdditionalConnection()
        heldStream.get(5, TimeUnit.SECONDS)
        assertThat(gossipConnected(router1)).isFalse

        // Like a peer closing one of the connections both peers dialed at the same time
        streamConnection.close().get(5, TimeUnit.SECONDS)

        waitFor { gossipConnected(router1) && gossipConnected(router2) }
        assertThat(router1.submitOnEventThread { router1.peers[0].getOutboundHandler()!!.stream.connection }.join())
            .isSameAs(remainingConnection)
    }

    @Test
    fun `gossip doesn't open a second stream when the old one is dropped after the peer reconnected`() {
        val streamsFromHost1 = AtomicInteger()
        host2.addStreamVisitor { if (!it.isInitiator) streamsFromHost1.incrementAndGet() }
        val host1Streams = CopyOnWriteArrayList<Stream>()
        host1.addStreamVisitor { if (it.isInitiator) host1Streams += it }
        val oldConnection = host1.network.connect(host2.peerId, host2Address).get(10, TimeUnit.SECONDS)
        waitFor { gossipConnected(router1) && gossipConnected(router2) }

        // Holds router1's event thread, so that it only sees the old streams go once the stream
        // over the new connection was handed to it already. Held for longer than waitFor waits, so
        // that it can't let go before that.
        val eventThreadHeld = CountDownLatch(1)
        router1.runOnEventThread { eventThreadHeld.await(30, TimeUnit.SECONDS) }
        try {
            oldConnection.close().get(5, TimeUnit.SECONDS)
            val newConnection = host1.network.connect(host2.peerId, host2Address).get(10, TimeUnit.SECONDS)
            // Gossip marks the new stream ready, which makes it the one the drop of the old stream is
            // compared with, before handing it to the router, which puts its handler in the pipeline
            waitFor { host1Streams.any { it.connection === newConnection && it.hasRouterHandler() } }
        } finally {
            // a failed wait must not leave the event thread blocked through the teardown
            eventThreadHeld.countDown()
        }

        waitFor { gossipConnected(router1) && gossipConnected(router2) }
        // Once router1 has processed the drop, a stream reopened for it is opened straight away, or
        // after FIRST_RETRY_DELAY if it counted as a second failure. Gives it that long, and some
        // margin for the open to reach host2, to show up.
        router1.submitOnEventThread { }.join()
        Thread.sleep(SingleOutboundStreamPerPeer.FIRST_RETRY_DELAY.toMillis() + 500)
        assertThat(streamsFromHost1.get()).isEqualTo(2)
    }

    private fun Stream.hasRouterHandler() =
        (this as P2PChannelOverNetty).nettyChannel.pipeline().get(P2PService.StreamHandler::class.java) != null

    private class DropInbound : ChannelInboundHandlerAdapter() {
        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            ReferenceCountUtil.release(msg)
        }
    }

    /**
     * [io.libp2p.core.Network.connect] reuses an existing connection, so a second one to the same
     * peer has to be dialed via the transport directly.
     */
    private fun dialAdditionalConnection(): Connection {
        val addr = host2Address
        val transport = host1.network.transports.first { it.handles(addr) }
        val connection = transport.dial(addr, host1.network.connectionHandler).get(10, TimeUnit.SECONDS)
        waitFor { host2.network.connections.count { it.secureSession().remoteId == host1.peerId } == 2 }
        return connection
    }

    // router state is only safe to read on its event thread

    private fun peer(router: GossipRouter): PeerHandler = router.submitOnEventThread { router.peers.single() }.join()

    private fun gossipConnected(router: GossipRouter) =
        router.submitOnEventThread {
            router.peers.size == 1 &&
                router.peers[0].getInboundHandler() != null &&
                router.peers[0].getOutboundHandler() != null
        }.join()

    private fun recovered(router: GossipRouter, stalePeer: PeerHandler) = router.submitOnEventThread {
        val peer = router.peers.singleOrNull()
        val streams = listOfNotNull(peer?.getInboundHandler(), peer?.getOutboundHandler())
        peer != null && peer !== stalePeer &&
            streams.size == 2 && streams.none { it.stream.connection.closeFuture().isDone } &&
            router.mesh[topic.topic]?.contains(peer) == true
    }.join()
}
