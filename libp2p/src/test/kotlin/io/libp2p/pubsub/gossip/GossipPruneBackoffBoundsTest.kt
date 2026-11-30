package io.libp2p.pubsub.gossip

import io.libp2p.core.PeerId
import io.libp2p.etc.types.millis
import io.libp2p.etc.types.seconds
import io.libp2p.pubsub.Topic
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pubsub.pb.Rpc
import java.time.Duration

/**
 * Bounds on the PRUNE backoff state a remote peer can make us keep: which topics earn an entry,
 * how long an entry lives, and what backoff value we are willing to take from the wire.
 *
 * The map itself has no public accessor, so the retention assertions read it reflectively, as
 * [io.libp2p.pubsub.ControlEnvelopeFloodAttackTest] does for its own bound. Everything that can be
 * observed from the outside - whether a GRAFT goes out - is asserted on the wire instead.
 */
class GossipPruneBackoffBoundsTest : GossipTestsBase() {

    @Suppress("UNCHECKED_CAST")
    private fun GossipRouter.backOffs(): Map<Pair<PeerId, Topic>, Long> =
        GossipRouter::class.java.getDeclaredField("backoffExpireTimes")
            .also { it.isAccessible = true }
            .get(this) as Map<Pair<PeerId, Topic>, Long>

    private fun pruneRpc(vararg prunes: Rpc.ControlPrune.Builder): Rpc.RPC =
        Rpc.RPC.newBuilder().setControl(
            Rpc.ControlMessage.newBuilder().also { ctrl -> prunes.forEach { ctrl.addPrune(it) } }
        ).build()

    private fun prune(topic: Topic, backoffSeconds: Long? = null): Rpc.ControlPrune.Builder =
        Rpc.ControlPrune.newBuilder().setTopicID(topic)
            .also { if (backoffSeconds != null) it.setBackoff(backoffSeconds) }

    /** Subscribes both sides to [topic] and lets the mesh settle. */
    private fun TwoRoutersTest.joinTopic(topic: Topic) {
        mockRouter.subscribe(topic)
        gossipRouter.subscribe(topic)
        fuzz.timeController.addTime(2.seconds)
        mockRouter.inboundMessages.clear()
    }

    @Test
    fun `PRUNE for a topic we have not joined records no backoff`() {
        val test = TwoRoutersTest()
        // the peer is subscribed to the topic, we are not: nothing about this PRUNE is ours
        test.mockRouter.subscribe("topic1")
        test.fuzz.timeController.addTime(1.seconds)

        test.mockRouter.sendToSingle(pruneRpc(prune("topic1", 600)))
        test.fuzz.timeController.addTime(10.millis)

        assertTrue(
            test.gossipRouter.backOffs().isEmpty(),
            "a PRUNE for a topic that is not in our mesh must not create backoff state"
        )
    }

    @Test
    fun `PRUNE for a topic we have joined still records backoff`() {
        val test = TwoRoutersTest()
        test.joinTopic("topic1")
        val peer = test.router2.peerId
        val sentAt = test.fuzz.timeController.time

        test.mockRouter.sendToSingle(pruneRpc(prune("topic1", 30)))
        test.fuzz.timeController.addTime(10.millis)

        val backOffs = test.gossipRouter.backOffs()
        assertEquals(setOf(peer to "topic1"), backOffs.keys)
        assertEquals(
            sentAt + 30.seconds.toMillis(),
            backOffs.getValue(peer to "topic1"),
            "the backoff the peer asked for is the one we apply"
        )
    }

    @Test
    fun `a later PRUNE cannot shorten a backoff we are already serving`() {
        val test = TwoRoutersTest()
        test.joinTopic("topic1")
        val peer = test.router2.peerId
        val sentAt = test.fuzz.timeController.time

        test.mockRouter.sendToSingle(pruneRpc(prune("topic1", 600)))
        test.fuzz.timeController.addTime(10.millis)
        test.mockRouter.sendToSingle(pruneRpc(prune("topic1", 1)))
        test.fuzz.timeController.addTime(10.millis)

        assertEquals(
            sentAt + 600.seconds.toMillis(),
            test.gossipRouter.backOffs().getValue(peer to "topic1"),
            "a peer must not be able to shorten its own backoff by sending a smaller one"
        )
    }

    @Test
    fun `PRUNE from a peer that is not in the mesh allocates no per-topic score state`() {
        // D = 0 keeps the mesh empty, so the peer is a topic peer we never GRAFTed. Reporting it
        // as pruned would be wrong and would have GossipScore create topic score state for it.
        val test = TwoRoutersTest(
            coreParams = GossipParams(D = 0, DLow = 0, DHigh = 0, DScore = 0, DOut = 0, DLazy = 0)
        )
        test.joinTopic("topic1")
        assertTrue(test.gossipRouter.mesh.getValue("topic1").isEmpty(), "mesh stays empty with D = 0")

        test.mockRouter.sendToSingle(pruneRpc(prune("topic1", 30)))
        test.fuzz.timeController.addTime(10.millis)

        assertTrue(
            test.gossipRouter.score.testPeerScores.values.all { it.topicScores.isEmpty() },
            "we were never meshed with this peer, so there is nothing to report as pruned"
        )
        assertEquals(1, test.gossipRouter.backOffs().size, "the backoff itself is still recorded")
    }

    @Test
    fun `expired backoff entries are dropped by the heartbeat`() {
        val test = TwoRoutersTest()
        test.joinTopic("topic1")

        test.mockRouter.sendToSingle(pruneRpc(prune("topic1", 30)))
        test.fuzz.timeController.addTime(10.millis)
        assertEquals(1, test.gossipRouter.backOffs().size)

        // still inside backoff + slack, so isBackOffWithSlack needs the entry
        test.fuzz.timeController.addTime(30.seconds)
        assertEquals(
            1,
            test.gossipRouter.backOffs().size,
            "an entry must survive until the slack window closes"
        )

        test.fuzz.timeController.addTime(test.coreParams.backoffSlack.plusSeconds(1))
        assertTrue(
            test.gossipRouter.backOffs().isEmpty(),
            "once the slack window has closed the entry is dead weight"
        )
    }

    @Test
    fun `an absurd backoff from the wire is capped instead of overflowing`() {
        val test = TwoRoutersTest()
        test.joinTopic("topic1")
        test.joinTopic("topic2")
        val peer = test.router2.peerId
        val capMillis = test.coreParams.maxAcceptedPruneBackoff.toMillis()
        val sentAt = test.fuzz.timeController.time

        // -1 is how a uint64 of 2^64-1 reaches us, and Long.MAX_VALUE seconds overflows
        // Duration.toMillis(). The trailing PRUNE proves the rest of the RPC still gets processed:
        // before the cap, the overflow threw out of handlePrune and abandoned the whole control list.
        test.mockRouter.sendToSingle(
            pruneRpc(
                prune("topic1", -1L),
                prune("topic2", Long.MAX_VALUE)
            )
        )
        test.fuzz.timeController.addTime(10.millis)

        val backOffs = test.gossipRouter.backOffs()
        assertEquals(setOf(peer to "topic1", peer to "topic2"), backOffs.keys)
        backOffs.forEach { (key, expireTime) ->
            assertEquals(
                sentAt + capMillis,
                expireTime,
                "backoff for $key should be capped at maxAcceptedPruneBackoff"
            )
        }
    }

    @Test
    fun `a backoff under the cap is taken as sent`() {
        val test = TwoRoutersTest(
            coreParams = GossipParams(maxAcceptedPruneBackoff = Duration.ofSeconds(100))
        )
        test.joinTopic("topic1")
        val peer = test.router2.peerId
        val sentAt = test.fuzz.timeController.time

        test.mockRouter.sendToSingle(pruneRpc(prune("topic1", 100)))
        test.fuzz.timeController.addTime(10.millis)

        assertEquals(
            sentAt + 100.seconds.toMillis(),
            test.gossipRouter.backOffs().getValue(peer to "topic1"),
            "a value exactly at the cap is not rounded away"
        )
    }

    @Test
    fun `PRUNEs for joined topics from many identities cannot evict an honest peer's backoff`() {
        // The topic guard alone does not close this: the flooded topics are ones we really have
        // joined, so each (peer, topic) pair is a legitimate key. What stops it is that a backoff a
        // peer asks for is never allowed to push an existing one out of the capacity-bounded map.
        val floodPeerCount = 11
        val floodTopicCount = 1000
        assertTrue(
            floodPeerCount * floodTopicCount > MaxBackoffEntries,
            "the flood has to be big enough to fill the map"
        )

        val test = ManyRoutersTest(mockRouterCount = floodPeerCount + 1)
        test.connectAll()
        val honest = test.routers[0]

        val floodTopics = (0 until floodTopicCount).map { "flood-topic-$it" }
        test.gossipRouter.subscribe(*(floodTopics + "honest-topic").toTypedArray())
        test.mockRouters[0].subscribe("honest-topic")
        test.fuzz.timeController.addTime(2.seconds)

        // the honest peer PRUNEs us first, so its entry is the oldest one in the map
        test.mockRouters[0].sendToSingle(pruneRpc(prune("honest-topic", 600)))
        test.fuzz.timeController.addTime(10.millis)
        assertTrue(test.gossipRouter.backOffs().containsKey(honest.peerId to "honest-topic"))
        test.mockRouters[0].inboundMessages.clear()

        // every other peer PRUNEs us on every topic we hold, with the longest backoff we accept
        val floodBackoff = test.params.maxAcceptedPruneBackoff.seconds
        (1..floodPeerCount).forEach { router ->
            val ctrl = Rpc.ControlMessage.newBuilder()
            floodTopics.forEach { ctrl.addPrune(prune(it, floodBackoff)) }
            test.mockRouters[router].sendToSingle(Rpc.RPC.newBuilder().setControl(ctrl).build())
            test.fuzz.timeController.addTime(10.millis)
        }

        assertTrue(
            test.gossipRouter.backOffs().containsKey(honest.peerId to "honest-topic"),
            "an honest backoff must survive peers filling the map on topics we did join"
        )
        test.fuzz.timeController.addTime(5.seconds)
        assertEquals(
            0,
            test.mockRouters[0].inboundMessages
                .count { it.hasControl() && it.control.graftList.any { g -> g.topicID == "honest-topic" } },
            "and it must still keep the heartbeat from GRAFTing that peer"
        )
    }

    @Test
    fun `a flood of unknown-topic PRUNEs cannot evict an honest peer's backoff`() {
        val test = ManyRoutersTest(mockRouterCount = 2)
        test.connectAll()
        val honest = test.routers[0]

        test.gossipRouter.subscribe("topic1")
        test.mockRouters[0].subscribe("topic1")
        test.fuzz.timeController.addTime(2.seconds)

        // the honest peer PRUNEs us on a topic we really have joined, asking for a long backoff
        test.mockRouters[0].sendToSingle(pruneRpc(prune("topic1", 600)))
        test.fuzz.timeController.addTime(10.millis)
        assertTrue(test.gossipRouter.backOffs().containsKey(honest.peerId to "topic1"))
        test.mockRouters[0].inboundMessages.clear()

        // the second peer tries to push it out of the capacity-bounded map
        val flood = Rpc.ControlMessage.newBuilder()
        repeat(MaxBackoffEntries + 1) { flood.addPrune(prune("flood-topic-$it")) }
        test.mockRouters[1].sendToSingle(Rpc.RPC.newBuilder().setControl(flood).build())
        test.fuzz.timeController.addTime(10.millis)

        assertEquals(
            1,
            test.gossipRouter.backOffs().size,
            "none of the flooded topics is one we joined, so none of them is stored"
        )
        assertTrue(test.gossipRouter.backOffs().containsKey(honest.peerId to "topic1"))

        // and the backoff still does what it is there for
        test.fuzz.timeController.addTime(5.seconds)
        assertEquals(
            0,
            test.mockRouters[0].inboundMessages
                .count { it.hasControl() && it.control.graftList.any { g -> g.topicID == "topic1" } },
            "the heartbeat must not GRAFT a peer that still has us in backoff"
        )
    }
}
