package io.libp2p.pubsub.gossip

import io.libp2p.core.Connection
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.etc.util.P2PService.PeerHandler
import io.libp2p.pubsub.PubsubProtocol.Gossip_V_1_3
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

    // the router takes its handlers once, so a test replaces this one to change what a drop does
    private var onDrop: (Stream, Connection?) -> Unit = { stream, conn -> drops += stream to conn }

    init {
        gossipRouterA.attachOutboundStreams(
            { stream, conn -> onDrop(stream, conn) },
            { rejected, kept -> rejections += rejected.channel to kept.channel }
        )
    }

    @Test
    fun `notifies the drop of a peer with its outbound stream and the connection of its inbound one`() {
        val outbound = routerA.connect(routerB)
        val inbound = routerB.connect(routerA)
        // whether our outbound and the peer's inbound stream were still open when the handler ran
        val openOnDrop = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        onDrop = { stream, conn ->
            openOnDrop += outbound.ch1.isOpen to inbound.ch2.isOpen
            drops += stream to conn
        }
        waitFor { peerStreams() == 2 }
        val (outboundStream, inboundConnection) =
            gossipRouterA.submitOnEventThread {
                val peer = gossipRouterA.peers[0]
                peer.getOutboundHandler()!!.stream to peer.getInboundHandler()!!.stream.connection
            }.get(5, TimeUnit.SECONDS)

        inbound.ch2.close()

        waitFor { peerStreams() == 0 }
        assertThat(drops).containsExactly(outboundStream to inboundConnection)
        // both were asked to close first, so the peer gets the reset ahead of our next stream
        assertThat(openOnDrop).containsExactly(false to false)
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
        gossipRouterC.attachOutboundStreams({ stream, _ -> dropsC += stream }, { _, _ -> })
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

    @Test
    fun `releases the extension negotiation state of a peer even when releasing its other state throws`() {
        val throwingRouter = TestRouter("C", ThrowingReleaseRouterBuilder().apply { protocol = Gossip_V_1_3 }.build())
        val gossipRouterC = throwingRouter.router as GossipRouter
        val routerD = TestRouter("D", GossipRouterBuilder(protocol = Gossip_V_1_3).build())
        val gossipRouterD = routerD.router as GossipRouter
        val peerC = throwingRouter.peerId
        val peerD = routerD.peerId
        fun negotiated(router: GossipRouter, peer: PeerId) =
            router.submitOnEventThread {
                router.gossipExtensionsState.hasSentControlExtensionsTo(peer) &&
                    router.gossipExtensionsState.hasReceivedControlExtensionsFrom(peer)
            }.get(5, TimeUnit.SECONDS)
        val outbound = throwingRouter.connect(routerD)
        val inbound = routerD.connect(throwingRouter)
        waitFor { negotiated(gossipRouterC, peerD) && negotiated(gossipRouterD, peerC) }

        inbound.ch2.close()
        // D drops C too, cleanly, so both sides start the next peering from scratch
        inbound.ch1.close()
        outbound.ch2.close()

        waitFor { gossipRouterC.submitOnEventThread { gossipRouterC.peers.isEmpty() }.get(5, TimeUnit.SECONDS) }
        waitFor { gossipRouterD.submitOnEventThread { gossipRouterD.peers.isEmpty() }.get(5, TimeUnit.SECONDS) }
        assertThat(
            gossipRouterC.submitOnEventThread {
                gossipRouterC.gossipExtensionsState.hasSentControlExtensionsTo(peerD) ||
                    gossipRouterC.gossipExtensionsState.hasReceivedControlExtensionsFrom(peerD)
            }.get(5, TimeUnit.SECONDS)
        ).isFalse()

        // the next peering negotiates the extensions again, without C taking D's ones as a repeat
        throwingRouter.connect(routerD)
        routerD.connect(throwingRouter)
        waitFor { negotiated(gossipRouterC, peerD) && negotiated(gossipRouterD, peerC) }
        // sent after D's ControlExtensions on the same stream, so C has processed those once it sees this
        gossipRouterD.subscribe("topic")
        waitFor { gossipRouterC.getPeerTopics().join()[peerD].orEmpty().contains("topic") }
        val score = gossipRouterC.score as DefaultGossipScore
        assertThat(
            gossipRouterC.submitOnEventThread { score.peerScores[peerD]?.behaviorPenalty ?: 0.0 }
                .get(5, TimeUnit.SECONDS)
        ).isZero()
    }

    private class ThrowingReleaseRouterBuilder : GossipRouterBuilder() {
        override fun createGossipRouter(): GossipRouter {
            val score = DefaultGossipScore(scoreParams, scheduledAsyncExecutor, currentTimeSupplier)
            val router = object : GossipRouter(
                params = params,
                scoreParams = scoreParams,
                currentTimeSupplier = currentTimeSupplier,
                random = random,
                name = "throwing",
                mCache = mCache,
                score = score,
                subscriptionTopicSubscriptionFilter = subscriptionTopicSubscriptionFilter,
                protocol = protocol,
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
            // as GossipRouterBuilder does, so router misbehaviour reaches the score
            router.eventBroadcaster.listeners += score
            return router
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
