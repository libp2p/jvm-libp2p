package io.libp2p.etc.util

import io.libp2p.pubsub.TestRouter
import io.libp2p.pubsub.gossip.GossipRouter
import io.libp2p.pubsub.gossip.GossipRouterEventListener
import io.libp2p.pubsub.gossip.builders.GossipRouterBuilder
import io.libp2p.transport.implementation.StreamOverNetty
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.netty.channel.Channel
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class P2PServiceSemiDuplexTest {

    private val routerA = TestRouter("A", GossipRouterBuilder().build())
    private val routerB = TestRouter("B", GossipRouterBuilder().build())
    private val gossipRouterA = routerA.router as GossipRouter

    @Test
    fun `stream added after the other stream of its peer was closed is not paired with the stale peer`() {
        assertNewStreamReplacesStalePeer()
    }

    @Test
    fun `stream added after the other stream of its peer was closed is kept when dropping the stale peer throws`() {
        gossipRouterA.attachOutboundStreams(
            mockk { every { streamDropped(any(), any()) } throws RuntimeException("Test exception") }
        )
        val listener = mockk<GossipRouterEventListener>(relaxed = true)
        gossipRouterA.eventBroadcaster.listeners += listener

        assertNewStreamReplacesStalePeer()
        // the stale peer is still notified as disconnected, for the score to release it
        verify(exactly = 1) { listener.notifyDisconnected(routerB.peerId) }
    }

    private fun assertNewStreamReplacesStalePeer() {
        val outbound = routerA.connect(routerB)
        val inbound = routerB.connect(routerA)
        waitFor { peerChannels() == listOf(outbound.ch1 to inbound.ch2) }

        // The remote resets its stream and opens a new one right after. Hold the event thread so that
        // the new stream is added before the unregistration of the reset one reaches the event thread
        val eventThreadHeld = CountDownLatch(1)
        gossipRouterA.runOnEventThread { eventThreadHeld.await(5, TimeUnit.SECONDS) }
        val newInbound = routerB.connect(routerA)
        inbound.ch2.close()
        eventThreadHeld.countDown()

        waitFor { peerChannels().singleOrNull()?.second == newInbound.ch2 }
        // let the stale stream unregistration be processed too
        gossipRouterA.submitOnEventThread { }.get(5, TimeUnit.SECONDS)
        assertThat(peerChannels().map { it.second }).containsExactly(newInbound.ch2)
        assertThat(newInbound.ch2.isOpen).isTrue()
    }

    private fun peerChannels(): List<Pair<Channel?, Channel?>> =
        gossipRouterA.submitOnEventThread {
            gossipRouterA.peers.map { it.getOutboundHandler()?.nettyChannel to it.getInboundHandler()?.nettyChannel }
        }.get(5, TimeUnit.SECONDS)

    private val P2PService.StreamHandler.nettyChannel get() = (stream as StreamOverNetty).nettyChannel

    private fun waitFor(predicate: () -> Boolean) {
        repeat(100) {
            if (predicate()) return
            Thread.sleep(50)
        }
        throw TimeoutException("Timeout waiting for condition")
    }
}
