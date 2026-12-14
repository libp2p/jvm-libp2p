package io.libp2p.pubsub.gossip

import io.libp2p.core.Connection
import io.libp2p.core.Stream
import io.libp2p.etc.util.P2PService.PeerHandler
import io.libp2p.pubsub.PubsubProtocol
import io.libp2p.pubsub.TestRouter
import io.libp2p.pubsub.gossip.builders.GossipRouterBuilder
import io.libp2p.transport.implementation.StreamOverNetty
import io.netty.channel.Channel
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class GossipRouterOutboundStreamDroppedTest {

    private val routerA = TestRouter("A", GossipRouterBuilder().build())
    private val routerB = TestRouter("B", GossipRouterBuilder().build())
    private val gossipRouterA = routerA.router as GossipRouter

    private val drops = CopyOnWriteArrayList<Pair<Stream, Connection?>>()
    private val rejections = CopyOnWriteArrayList<Pair<Channel, Channel>>()

    init {
        gossipRouterA.outboundStreamDroppedHandler = { stream, conn -> drops += stream to conn }
        gossipRouterA.outboundStreamRejectedHandler = { rejected, kept -> rejections += rejected.channel to kept.channel }
    }

    @Test
    fun `notifies the drop of a peer with its outbound stream and the connection of its inbound one`() {
        val outbound = routerA.connect(routerB)
        val inbound = routerB.connect(routerA)
        waitFor { peerStreams() == 2 }
        val (outboundStream, inboundConnection) =
            gossipRouterA.submitOnEventThread {
                val peer = gossipRouterA.peers[0]
                peer.getOutboundHandler()!!.stream to peer.getInboundHandler()!!.stream.connection
            }.get(5, TimeUnit.SECONDS)

        inbound.ch2.close()

        waitFor { peerStreams() == 0 }
        assertThat(drops).containsExactly(outboundStream to inboundConnection)
        assertThat(outbound.ch1.isOpen).isFalse()
    }

    @Test
    fun `doesn't notify the drop of a peer without an outbound stream`() {
        val inbound = routerB.connect(routerA)
        waitFor { peerStreams() == 1 }

        inbound.ch2.close()

        waitFor { peerStreams() == 0 }
        assertThat(drops).isEmpty()
    }

    @Test
    fun `notifies our stream rejected as a duplicate with the outbound stream the peer had`() {
        val outbound = routerA.connect(routerB)
        waitFor { peerStreams() == 1 }

        val duplicate = routerA.connect(routerB)

        waitFor { rejections.isNotEmpty() }
        assertThat(rejections).containsExactly(duplicate.ch1 to outbound.ch1)
    }

    @Test
    fun `notifies our stream rejected as a third one with the outbound stream the peer had`() {
        val outbound = routerA.connect(routerB)
        routerB.connect(routerA)
        waitFor { peerStreams() == 2 }

        val third = routerA.connect(routerB)

        waitFor { rejections.isNotEmpty() }
        assertThat(rejections).containsExactly(third.ch1 to outbound.ch1)
    }

    @Test
    fun `doesn't notify an inbound stream rejected as a duplicate`() {
        routerB.connect(routerA)
        waitFor { peerStreams() == 1 }

        val duplicate = routerB.connect(routerA)

        waitFor { !duplicate.ch2.isOpen }
        assertThat(rejections).isEmpty()
    }

    @Test
    fun `notifies the drop of a peer even when releasing its state throws`() {
        val throwingRouter = TestRouter("C", ThrowingReleaseRouterBuilder().build())
        val gossipRouterC = throwingRouter.router as GossipRouter
        val dropsC = CopyOnWriteArrayList<Stream>()
        gossipRouterC.outboundStreamDroppedHandler = { stream, _ -> dropsC += stream }
        val outbound = throwingRouter.connect(routerB)
        val inbound = routerB.connect(throwingRouter)
        waitFor { gossipRouterC.submitOnEventThread { gossipRouterC.peers.size }.get(5, TimeUnit.SECONDS) == 1 }
        waitFor {
            gossipRouterC.submitOnEventThread { gossipRouterC.peers[0].getInboundHandler() != null }
                .get(5, TimeUnit.SECONDS)
        }

        inbound.ch2.close()

        waitFor { gossipRouterC.submitOnEventThread { gossipRouterC.peers.isEmpty() }.get(5, TimeUnit.SECONDS) }
        waitFor { dropsC.isNotEmpty() }
        assertThat(dropsC.map { it.channel }).containsExactly(outbound.ch1)
    }

    private class ThrowingReleaseRouterBuilder : GossipRouterBuilder() {
        override fun createGossipRouter(): GossipRouter =
            object : GossipRouter(
                params = params,
                scoreParams = scoreParams,
                currentTimeSupplier = currentTimeSupplier,
                random = random,
                name = "throwing",
                mCache = mCache,
                score = DefaultGossipScore(scoreParams, scheduledAsyncExecutor, currentTimeSupplier),
                subscriptionTopicSubscriptionFilter = subscriptionTopicSubscriptionFilter,
                protocol = PubsubProtocol.Gossip_V_1_1,
                executor = scheduledAsyncExecutor,
                messageFactory = messageFactory,
                seenMessages = seenCache,
                messageValidator = messageValidator
            ) {
                override fun releasePeerState(peer: PeerHandler) {
                    super.releasePeerState(peer)
                    throw RuntimeException("Test exception")
                }
            }
    }

    private val Stream.channel get() = (this as StreamOverNetty).nettyChannel

    /** The number of streams of the peer A has, 0 without a peer */
    private fun peerStreams(): Int =
        gossipRouterA.submitOnEventThread {
            gossipRouterA.peers.singleOrNull()
                ?.let { listOfNotNull(it.getInboundHandler(), it.getOutboundHandler()).size }
                ?: 0
        }.get(5, TimeUnit.SECONDS)
}
