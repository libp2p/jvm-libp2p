package io.libp2p.pubsub.gossip

import io.libp2p.core.PeerId
import io.libp2p.core.multiformats.Multiaddr
import io.libp2p.core.pubsub.ValidationResult
import io.libp2p.pubsub.PubsubMessage
import io.libp2p.pubsub.Topic
import io.netty.buffer.Unpooled
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.SoftAssertions.assertSoftly
import org.junit.jupiter.api.Test
import pubsub.pb.Rpc
import java.io.ByteArrayOutputStream
import java.util.Optional

/**
 * A peer has two gossip streams: the one we opened to write on and the one it opened to write on.
 * Dropping the peer when the first of them closes leaves the second one readable, so an RPC already
 * read from it is processed behind the disconnect. Anything such an RPC creates is keyed by a peer
 * that has been dropped, and the disconnect that would release it has been and gone.
 *
 * The ordering here is the one a remote peer gets by resetting our stream while it keeps writing on
 * its own: the disconnect and the RPC are queued on the router event thread in that order.
 */
class GossipLateInboundAfterDropTest : GossipTestsBase() {

    private val topic: Topic = "topic-1"

    @Test
    fun `an RPC processed after the peer was dropped leaves no state behind`() {
        val test = TwoRoutersTest()
        val router = test.gossipRouter
        val listener = RpcRecordingListener()
        router.eventBroadcaster.listeners += listener
        router.subscribe(topic)

        // Positive control: on a healthy peering this very RPC is processed, subscription and all.
        test.mockRouter.sendToSingle(subscribeAndGraft())
        assertSoftly {
            it.assertThat(listener.rpcReceived).hasSize(1)
            it.assertThat(listener.rpcDropped).isEmpty()
            it.assertThat(listener.meshed).containsExactly(topic)
            it.assertThat(router.getPeerTopics().join()).containsOnlyKeys(test.router2.peerId)
        }

        // Close the stream we write on, then put the same RPC on the stream the peer writes on
        // before the router has had a chance to close it. Both land on the event thread, disconnect
        // first.
        router.runOnEventThread {
            test.connection.conn1.ch1.close()
            test.connection.conn2.ch2.writeInbound(delimited(subscribeAndGraft()))
        }

        assertSoftly {
            // The late RPC was never processed, not processed and then cleaned up after.
            it.assertThat(listener.rpcReceived).hasSize(1)
            // The drop is reported rather than being silent, so it moves the rpc_dropped counter.
            it.assertThat(listener.rpcDropped).hasSize(1)
            it.assertThat(router.peers).isEmpty()
            it.assertThat(router.getPeerTopics().join()).isEmpty()
            it.assertThat(router.mesh.values.flatten()).isEmpty()
        }
    }

    private class RpcRecordingListener : GossipRouterEventListener {
        val rpcReceived = mutableListOf<Rpc.RPC>()
        val rpcDropped = mutableListOf<Rpc.RPC>()
        val meshed = mutableListOf<Topic>()

        override fun notifyRpcReceived(peerId: PeerId, rpc: Rpc.RPC) {
            rpcReceived += rpc
        }
        override fun notifyRpcDropped(peerId: PeerId, rpc: Rpc.RPC) {
            rpcDropped += rpc
        }
        override fun notifyMeshed(peerId: PeerId, topic: Topic) {
            meshed += topic
        }

        override fun notifyDisconnected(peerId: PeerId) {}
        override fun notifyConnected(peerId: PeerId, peerAddress: Multiaddr) {}
        override fun notifyUnseenMessage(peerId: PeerId, msg: PubsubMessage) {}
        override fun notifySeenMessage(
            peerId: PeerId,
            msg: PubsubMessage,
            validationResult: Optional<ValidationResult>
        ) {}
        override fun notifyUnseenValidMessage(peerId: PeerId, msg: PubsubMessage) {}
        override fun notifyPruned(peerId: PeerId, topic: Topic) {}
        override fun notifyRouterMisbehavior(peerId: PeerId, count: Int) {}
        override fun notifySlowPeer(peerId: PeerId) {}
    }

    private fun subscribeAndGraft(): Rpc.RPC =
        Rpc.RPC.newBuilder()
            .addSubscriptions(Rpc.RPC.SubOpts.newBuilder().setTopicid(topic).setSubscribe(true))
            .setControl(Rpc.ControlMessage.newBuilder().addGraft(Rpc.ControlGraft.newBuilder().setTopicID(topic)))
            .build()

    private fun delimited(rpc: Rpc.RPC) =
        Unpooled.wrappedBuffer(ByteArrayOutputStream().also { rpc.writeDelimitedTo(it) }.toByteArray())
}
