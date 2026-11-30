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

    companion object {
        // enough (peer, topic) pairs between them to put the map over MaxBackoffEntries
        private const val FLOOD_PEER_COUNT = 11
        private const val FLOOD_TOPIC_COUNT = 1000
    }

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

    /**
     * Subscribes the router to [FLOOD_TOPIC_COUNT] topics plus `honest-topic`, then has mock
     * routers 1..[FLOOD_PEER_COUNT] PRUNE every one of those topics with the longest backoff we
     * accept. That is more than [MaxBackoffEntries] entries, on topics we really have joined, so
     * the unknown-topic guard does not touch it.
     */
    private fun ManyRoutersTest.floodJoinedTopics() {
        val floodTopics = (0 until FLOOD_TOPIC_COUNT).map { "flood-topic-$it" }
        gossipRouter.subscribe(*(floodTopics + "honest-topic").toTypedArray())
        mockRouters[0].subscribe("honest-topic")
        fuzz.timeController.addTime(2.seconds)

        val floodBackoff = params.maxAcceptedPruneBackoff.seconds
        (1..FLOOD_PEER_COUNT).forEach { router ->
            val ctrl = Rpc.ControlMessage.newBuilder()
            floodTopics.forEach { ctrl.addPrune(prune(it, floodBackoff)) }
            mockRouters[router].sendToSingle(Rpc.RPC.newBuilder().setControl(ctrl).build())
            fuzz.timeController.addTime(10.millis)
        }
    }

    @Test
    fun `peers filling the map on joined topics cannot evict a connected peer's backoff`() {
        val test = ManyRoutersTest(mockRouterCount = FLOOD_PEER_COUNT + 1)
        test.connectAll()
        val honest = test.routers[0]

        // the honest peer PRUNEs us first, so its entry is the oldest one in the map
        test.gossipRouter.subscribe("honest-topic")
        test.mockRouters[0].subscribe("honest-topic")
        test.fuzz.timeController.addTime(2.seconds)
        test.mockRouters[0].sendToSingle(pruneRpc(prune("honest-topic", 600)))
        test.fuzz.timeController.addTime(10.millis)
        assertTrue(test.gossipRouter.backOffs().containsKey(honest.peerId to "honest-topic"))

        test.floodJoinedTopics()
        test.mockRouters[0].inboundMessages.clear()

        // then they all drop the connection, which is what makes their entries disposable
        (1..FLOOD_PEER_COUNT).forEach { test.connections[it].disconnect() }
        assertTrue(
            test.gossipRouter.backOffs().size > MaxBackoffEntries,
            "the flood has to put the map over capacity for the trim to have anything to do"
        )

        test.fuzz.timeController.addTime(5.seconds)

        assertTrue(
            test.gossipRouter.backOffs().size <= MaxBackoffEntries,
            "the heartbeat gives up entries left behind by peers that are gone"
        )
        assertTrue(
            test.gossipRouter.backOffs().containsKey(honest.peerId to "honest-topic"),
            "but never one we are still enforcing against a peer we are connected to"
        )
        assertEquals(
            0,
            test.mockRouters[0].inboundMessages
                .count { it.hasControl() && it.control.graftList.any { g -> g.topicID == "honest-topic" } },
            "so the heartbeat still will not GRAFT that peer"
        )
    }

    @Test
    fun `entries left behind by departed peers are given up without waiting for a heartbeat`() {
        // The heartbeat only starts once a peer activates an outbound stream, so the bound cannot
        // depend on it: a peer can open an inbound stream and write backoffs before that happens.
        val test = ManyRoutersTest(mockRouterCount = FLOOD_PEER_COUNT + 1)
        test.connectAll()

        test.floodJoinedTopics()
        (1..FLOOD_PEER_COUNT).forEach { test.connections[it].disconnect() }
        val sizeAfterFlood = test.gossipRouter.backOffs().size
        assertTrue(sizeAfterFlood > MaxBackoffEntries, "the flood has to put the map over the bound")

        // one more peer's worth of PRUNEs, with no heartbeat in between
        val ctrl = Rpc.ControlMessage.newBuilder()
        (0 until FLOOD_TOPIC_COUNT).forEach { ctrl.addPrune(prune("flood-topic-$it", 600)) }
        test.mockRouters[0].sendToSingle(Rpc.RPC.newBuilder().setControl(ctrl).build())
        test.fuzz.timeController.addTime(10.millis)

        assertTrue(
            test.gossipRouter.backOffs().size <= MaxBackoffEntries + MaxBackoffTrimWrites,
            "writing past the bound trims what the departed peers left behind"
        )
    }

    @Test
    fun `refreshing entries that are already there does not hold the map at its high water mark`() {
        val test = ManyRoutersTest(mockRouterCount = FLOOD_PEER_COUNT + 1)
        test.connectAll()

        test.floodJoinedTopics()
        // all but one of them leave, so most of the map is now entries nobody needs
        (2..FLOOD_PEER_COUNT).forEach { test.connections[it].disconnect() }
        assertTrue(test.gossipRouter.backOffs().size > MaxBackoffEntries)

        // the one still connected re-PRUNEs the topics it already has entries for, adding no keys
        val ctrl = Rpc.ControlMessage.newBuilder()
        (0 until FLOOD_TOPIC_COUNT).forEach { ctrl.addPrune(prune("flood-topic-$it", 3000)) }
        test.mockRouters[1].sendToSingle(Rpc.RPC.newBuilder().setControl(ctrl).build())
        test.fuzz.timeController.addTime(10.millis)

        assertTrue(
            test.gossipRouter.backOffs().size <= MaxBackoffEntries + MaxBackoffTrimWrites,
            "updates count towards the trim too, or the map stays at whatever size it reached"
        )
    }

    @Test
    fun `backoffs for topics we have left are given up before ones for topics we hold`() {
        val test = ManyRoutersTest(mockRouterCount = FLOOD_PEER_COUNT + 1)
        test.connectAll()
        val honest = test.routers[0]

        // the peers stay connected throughout, so only the topic rotation makes entries disposable
        test.floodJoinedTopics()
        test.mockRouters[0].sendToSingle(pruneRpc(prune("honest-topic", 600)))
        test.fuzz.timeController.addTime(10.millis)
        assertTrue(test.gossipRouter.backOffs().size > MaxBackoffEntries)

        test.gossipRouter.unsubscribe(
            *(0 until FLOOD_TOPIC_COUNT).map { "flood-topic-$it" }.toTypedArray()
        )
        test.fuzz.timeController.addTime(5.seconds)

        assertTrue(
            test.gossipRouter.backOffs().size <= MaxBackoffEntries,
            "topics we no longer hold are history, and history is what the bound applies to"
        )
        assertTrue(
            test.gossipRouter.backOffs().containsKey(honest.peerId to "honest-topic"),
            "the topic we did keep is not touched"
        )
    }

    @Test
    fun `a backoff is still recorded once peers have filled the map`() {
        val test = ManyRoutersTest(mockRouterCount = FLOOD_PEER_COUNT + 1)
        test.connectAll()
        val honest = test.routers[0]

        // flood first this time: a full map must not mean we stop honouring new backoffs
        test.floodJoinedTopics()
        test.mockRouters[0].inboundMessages.clear()

        test.mockRouters[0].sendToSingle(pruneRpc(prune("honest-topic", 600)))
        test.fuzz.timeController.addTime(10.millis)

        assertTrue(
            test.gossipRouter.backOffs().containsKey(honest.peerId to "honest-topic"),
            "an honest PRUNE arriving after the flood is still recorded"
        )
        test.fuzz.timeController.addTime(5.seconds)
        assertEquals(
            0,
            test.mockRouters[0].inboundMessages
                .count { it.hasControl() && it.control.graftList.any { g -> g.topicID == "honest-topic" } },
            "and is honoured: no GRAFT inside the backoff window"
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
