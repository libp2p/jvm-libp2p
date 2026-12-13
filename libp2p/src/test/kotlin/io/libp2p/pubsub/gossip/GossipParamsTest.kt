package io.libp2p.pubsub.gossip

import io.libp2p.etc.types.toWBytes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

class GossipParamsTest {

    /* GossipParams */

    @Test
    fun `test default gossip params`() {
        GossipParams.builder()
            .build()
    }

    @Test
    fun `backoffSlack defaults to one heartbeat interval`() {
        assertEquals(Duration.ofSeconds(1), GossipParams().backoffSlack)
        assertEquals(Duration.ofSeconds(1), GossipParams.builder().build().backoffSlack)
        assertEquals(Duration.ofMillis(700), GossipParams(heartbeatInterval = Duration.ofMillis(700)).backoffSlack)
        assertEquals(
            Duration.ofMillis(700),
            GossipParams.builder().heartbeatInterval(Duration.ofMillis(700)).build().backoffSlack
        )
    }

    @Test
    fun `explicit backoffSlack wins regardless of setter order`() {
        assertEquals(
            Duration.ofSeconds(3),
            GossipParams.builder().backoffSlack(Duration.ofSeconds(3)).heartbeatInterval(Duration.ofMillis(700)).build().backoffSlack
        )
        assertEquals(
            Duration.ofSeconds(3),
            GossipParams.builder().heartbeatInterval(Duration.ofMillis(700)).backoffSlack(Duration.ofSeconds(3)).build().backoffSlack
        )
        assertEquals(Duration.ZERO, GossipParams.builder().backoffSlack(Duration.ZERO).build().backoffSlack)
    }

    @Test
    fun `negative backoffSlack is rejected`() {
        assertThrows<IllegalArgumentException> { GossipParams(backoffSlack = Duration.ofSeconds(-1)) }
        assertThrows<IllegalArgumentException> { GossipParams.builder().backoffSlack(Duration.ofSeconds(-1)).build() }
    }

    @Test
    fun `maxAcceptedPruneBackoff defaults to an hour, or to pruneBackoff where that is longer`() {
        assertEquals(Duration.ofHours(1), GossipParams().maxAcceptedPruneBackoff)
        assertEquals(Duration.ofHours(1), GossipParams.builder().build().maxAcceptedPruneBackoff)
        assertEquals(
            Duration.ofHours(2),
            GossipParams(pruneBackoff = Duration.ofHours(2)).maxAcceptedPruneBackoff
        )
        assertEquals(
            Duration.ofHours(2),
            GossipParams.builder().pruneBackoff(Duration.ofHours(2)).build().maxAcceptedPruneBackoff
        )
    }

    @Test
    fun `explicit maxAcceptedPruneBackoff wins regardless of setter order`() {
        assertEquals(
            Duration.ofHours(3),
            GossipParams.builder().maxAcceptedPruneBackoff(Duration.ofHours(3)).pruneBackoff(Duration.ofHours(2)).build().maxAcceptedPruneBackoff
        )
        assertEquals(
            Duration.ofHours(3),
            GossipParams.builder().pruneBackoff(Duration.ofHours(2)).maxAcceptedPruneBackoff(Duration.ofHours(3)).build().maxAcceptedPruneBackoff
        )
    }

    @Test
    fun `maxAcceptedPruneBackoff below pruneBackoff is rejected`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .pruneBackoff(Duration.ofMinutes(10))
                .maxAcceptedPruneBackoff(Duration.ofMinutes(1))
                .build()
        }
        assertEquals("maxAcceptedPruneBackoff should be >= pruneBackoff", exception.message)
    }

    @Test
    fun `a maxAcceptedPruneBackoff too large to convert to milliseconds is rejected`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .maxAcceptedPruneBackoff(Duration.ofSeconds(Long.MAX_VALUE))
                .build()
        }
        assertEquals("maxAcceptedPruneBackoff is too large to convert to milliseconds", exception.message)
    }

    @Test
    fun `test valid gossip param all zero`() {
        GossipParams.builder()
            .D(0)
            .DOut(0)
            .DLow(0)
            .DHigh(0)
            .build()
    }

    @Test
    fun `test valid dout less than dlow bigger nums`() {
        GossipParams.builder()
            .D(2000)
            .DOut(1000)
            .DLow(2000)
            .DHigh(2000)
            .build()
    }

    @Test
    fun `test valid dout and dlow are zero`() {
        GossipParams.builder()
            .D(2)
            .DOut(0)
            .DLow(0)
            .DHigh(2)
            .build()
    }

    @Test
    fun `test invalid d is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .D(-1)
                .build()
        }
        assertEquals("D should be >= 0", exception.message)
    }

    @Test
    fun `test invalid dout is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .DOut(-1)
                .build()
        }
        assertEquals("DOut should be >= 0", exception.message)
    }

    @Test
    fun `test invalid dlow is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .DLow(-1)
                .build()
        }
        assertEquals("DLow should be >= 0", exception.message)
    }

    @Test
    fun `test invalid dhigh is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .DHigh(-1)
                .build()
        }
        assertEquals("DHigh should be >= 0", exception.message)
    }

    @Test
    fun `test invalid max IDONTWANT message IDs is zero`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .maxIDontWantMessageIds(0)
                .build()
        }
        assertEquals("maxIDontWantMessageIds should be > 0", exception.message)
    }

    @Test
    fun `test invalid dout same as dlow`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .DOut(1)
                .DLow(1)
                .build()
        }
        assertEquals("DOut should be < DLow or both 0", exception.message)
    }

    @Test
    fun `test invalid dout more than dlow`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .DOut(2)
                .DLow(1)
                .build()
        }
        assertEquals("DOut should be < DLow or both 0", exception.message)
    }

    @Test
    fun `test invalid dout greater than d div 2`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .D(2)
                .DOut(2)
                .DLow(3)
                .DHigh(2)
                .build()
        }
        assertEquals("DOut should be <= D/2", exception.message)
    }

    @Test
    fun `test invalid dlow greater than d`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .D(2)
                .DOut(1)
                .DLow(3)
                .DHigh(2)
                .build()
        }
        assertEquals("DLow should be <= D", exception.message)
    }

    @Test
    fun `test invalid dhigh less than d`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .D(2)
                .DOut(1)
                .DLow(2)
                .DHigh(1)
                .build()
        }
        assertEquals("DHigh should be >= D", exception.message)
    }

    @Test
    fun `test invalid gossip factor less than zero`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .gossipFactor(-0.01)
                .build()
        }
        assertEquals("gossipFactor should be in range [0.0, 1.0]", exception.message)
    }

    @Test
    fun `test invalid gossip factor more than one`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .gossipFactor(1.01)
                .build()
        }
        assertEquals("gossipFactor should be in range [0.0, 1.0]", exception.message)
    }

    @Test
    fun `test invalid slow peer pending bytes threshold`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .slowPeerPendingBytesThreshold(0)
                .build()
        }
        assertEquals("slowPeerPendingBytesThreshold should be > 0", exception.message)
    }

    @Test
    fun `test invalid slow peer heartbeat threshold`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .slowPeerHeartbeatThreshold(0)
                .build()
        }
        assertEquals("slowPeerHeartbeatThreshold should be > 0", exception.message)
    }

    @Test
    fun `test invalid maxTotalFields is zero`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipParams.builder()
                .maxTotalFields(0)
                .build()
        }
        assertEquals("maxTotalFields should be > 0 or null", exception.message)
    }

    @Test
    fun `maxIDontWantMessageIdsPerRpc defaults to 5000 and is independently settable`() {
        assertEquals(5000, GossipParams().maxIDontWantMessageIdsPerRpc)
        assertEquals(5000, GossipParams.builder().build().maxIDontWantMessageIdsPerRpc)
        assertEquals(
            77,
            GossipParams.builder().maxIDontWantMessageIdsPerRpc(77).build().maxIDontWantMessageIdsPerRpc
        )
    }

    @Test
    fun `takeBatch splits IDONTWANT across RPCs at the per-RPC cap`() {
        val params = GossipParams(maxIDontWantMessageIds = 50_000, maxIDontWantMessageIdsPerRpc = 5_000)
        val queue = object : DefaultGossipRpcPartsQueue(params) {}
        repeat(50_000) { queue.addIDontWant(ByteArray(20) { b -> (it + b).toByte() }.toWBytes()) }

        var batches = 0
        var worst = 0
        while (true) {
            val batch = queue.takeBatch() ?: break
            batches++
            worst = maxOf(worst, batch.rpc.control.idontwantList.sumOf { it.messageIDsCount })
        }

        assertEquals(10, batches)
        assertEquals(5_000, worst)
    }

    /* GossipScoreParams */

    @Test
    fun `test gossip scores disabled`() {
        GossipScoreParams.builder()
            .build()
    }

    @Test
    fun `test valid scores thresholds`() {
        GossipScoreParams.builder()
            .gossipThreshold(-0.01)
            .publishThreshold(-0.01)
            .graylistThreshold(-0.02)
            .build()
    }

    @Test
    fun `test valid publish threshold`() {
        GossipScoreParams.builder()
            .publishThreshold(-0.01)
            .graylistThreshold(-0.02)
            .build()
    }

    @Test
    fun `test valid graylist threshold`() {
        GossipScoreParams.builder()
            .graylistThreshold(-0.01)
            .build()
    }

    @Test
    fun `test valid score thresholds are big`() {
        GossipScoreParams.builder()
            .gossipThreshold(-1.01)
            .publishThreshold(-1.01)
            .graylistThreshold(-1.02)
            .build()
    }

    @Test
    fun `test invalid gossip threshold should be negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipScoreParams.builder()
                .gossipThreshold(0.01)
                .build()
        }
        assertEquals("gossipThreshold should be <= 0", exception.message)
    }

    @Test
    fun `test invalid publish threshold is greater than gossip threshold`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipScoreParams.builder()
                .gossipThreshold(-0.02)
                .publishThreshold(-0.01)
                .build()
        }
        assertEquals("publishThreshold should be <= than gossipThreshold", exception.message)
    }

    @Test
    fun `test invalid graylist threshold is equal to publish threshold`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipScoreParams.builder()
                .publishThreshold(-0.01)
                .graylistThreshold(-0.01)
                .build()
        }
        assertEquals("graylistThreshold should be < publishThreshold or both 0", exception.message)
    }

    @Test
    fun `test invalid graylist threshold is positive`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipScoreParams.builder()
                .graylistThreshold(0.01)
                .build()
        }
        assertEquals("graylistThreshold should be < publishThreshold or both 0", exception.message)
    }

    @Test
    fun `test invalid graylist threshold is disabled when others are not`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipScoreParams.builder()
                .gossipThreshold(-0.01)
                .publishThreshold(-0.02)
                .build()
        }
        assertEquals("graylistThreshold should be < publishThreshold or both 0", exception.message)
    }

    @Test
    fun `test valid accept px threshold`() {
        GossipScoreParams.builder()
            .acceptPXThreshold(0.01)
            .build()
    }

    @Test
    fun `test invalid accept px threshold is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipScoreParams.builder()
                .acceptPXThreshold(-0.01)
                .build()
        }
        assertEquals("acceptPXThreshold should be >= 0", exception.message)
    }

    @Test
    fun `test valid opportunistic graft threshold`() {
        GossipScoreParams.builder()
            .opportunisticGraftThreshold(0.01)
            .build()
    }

    @Test
    fun `test invalid opportunistic graft threshold is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipScoreParams.builder()
                .opportunisticGraftThreshold(-0.01)
                .build()
        }
        assertEquals("opportunisticGraftThreshold should be >= 0", exception.message)
    }

    /* GossipPeerScoreParams */

    @Test
    fun `test default gossip peer score params`() {
        GossipPeerScoreParams.builder()
            .build()
    }

    @Test
    fun `test valid topicScoreCap`() {
        GossipPeerScoreParams.builder()
            .topicScoreCap(0.01)
            .build()
    }

    @Test
    fun `test invalid topicScoreCap is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipPeerScoreParams.builder()
                .topicScoreCap(-0.01)
                .build()
        }
        assertEquals("topicScoreCap should be >= 0", exception.message)
    }

    @Test
    fun `test valid appSpecificWeight`() {
        GossipPeerScoreParams.builder()
            .appSpecificWeight(0.01)
            .build()
    }

    @Test
    fun `test invalid appSpecificWeight is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipPeerScoreParams.builder()
                .appSpecificWeight(-0.01)
                .build()
        }
        assertEquals("appSpecificWeight should be >= 0", exception.message)
    }

    @Test
    fun `test valid ipColocationFactorWeight with ipColocationFactorThreshold`() {
        GossipPeerScoreParams.builder()
            .ipColocationFactorWeight(-0.01)
            .ipColocationFactorThreshold(1)
            .build()
    }

    @Test
    fun `test invalid ipColocationFactorWeight is positive`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipPeerScoreParams.builder()
                .ipColocationFactorWeight(0.01)
                .ipColocationFactorThreshold(1)
                .build()
        }
        assertEquals("ipColocationFactorWeight should be <= 0", exception.message)
    }

    @Test
    fun `test invalid ipColocationFactorWeight is negative no ipColocationFactorThreshold`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipPeerScoreParams.builder()
                .ipColocationFactorWeight(-0.01)
                .build()
        }
        assertEquals("ipColocationFactorThreshold should be >= 1", exception.message)
    }

    @Test
    fun `test invalid ipColocationFactorWeight and invalid ipColocationFactorThreshold`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipPeerScoreParams.builder()
                .ipColocationFactorWeight(-0.01)
                .ipColocationFactorThreshold(0)
                .build()
        }
        assertEquals("ipColocationFactorThreshold should be >= 1", exception.message)
    }

    @Test
    fun `test valid behaviourPenaltyWeight`() {
        GossipPeerScoreParams.builder()
            .behaviourPenaltyWeight(-0.01)
            .build()
    }

    @Test
    fun `test invalid behaviourPenaltyWeight is positive`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipPeerScoreParams.builder()
                .behaviourPenaltyWeight(0.01)
                .build()
        }
        assertEquals("behaviourPenaltyWeight should be <= 0", exception.message)
    }

    @Test
    fun `test valid behaviourPenaltyDecay`() {
        GossipPeerScoreParams.builder()
            .behaviourPenaltyDecay(0.01)
            .build()
    }

    @Test
    fun `test valid behaviourPenaltyDecay is negative with behaviourPenaltyWeight`() {
        GossipPeerScoreParams.builder()
            .behaviourPenaltyWeight(-0.01)
            .behaviourPenaltyDecay(0.01)
            .build()
    }

    @Test
    fun `test invalid behaviourPenaltyDecay`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipPeerScoreParams.builder()
                .behaviourPenaltyDecay(1.01)
                .build()
        }
        assertEquals("behaviourPenaltyDecay should be in range (0.0, 1.0]", exception.message)
    }

    @Test
    fun `test invalid behaviourPenaltyDecay is negative with behaviourPenaltyWeight`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipPeerScoreParams.builder()
                .behaviourPenaltyWeight(-0.01)
                .behaviourPenaltyDecay(1.01)
                .build()
        }
        assertEquals("behaviourPenaltyDecay should be in range (0.0, 1.0]", exception.message)
    }

    @Test
    fun `test valid behaviourPenaltyThreshold`() {
        GossipPeerScoreParams.builder()
            .behaviourPenaltyThreshold(0.01)
            .build()
    }

    @Test
    fun `test invalid behaviourPenaltyThreshold is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipPeerScoreParams.builder()
                .behaviourPenaltyThreshold(-0.01)
                .build()
        }
        assertEquals("behaviourPenaltyThreshold should be >= 0", exception.message)
    }

    /* GossipTopicScoreParams */

    @Test
    fun `test default gossip topic score params`() {
        GossipTopicScoreParams.builder()
            .build()
    }

    @Test
    fun `test valid timeInMeshWeight`() {
        GossipTopicScoreParams.builder()
            .timeInMeshWeight(0.01)
            .build()
    }

    @Test
    fun `test invalid timeInMeshWeight is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipTopicScoreParams.builder()
                .timeInMeshWeight(-0.01)
                .build()
        }
        assertEquals("timeInMeshWeight should be >= 0", exception.message)
    }

    @Test
    fun `test valid timeInMeshCap`() {
        GossipTopicScoreParams.builder()
            .timeInMeshCap(0.01)
            .build()
    }

    @Test
    fun `test invalid timeInMeshCap is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipTopicScoreParams.builder()
                .timeInMeshCap(-0.01)
                .build()
        }
        assertEquals("timeInMeshCap should be >= 0", exception.message)
    }

    @Test
    fun `test valid firstMessageDeliveriesWeight`() {
        GossipTopicScoreParams.builder()
            .firstMessageDeliveriesWeight(0.01)
            .build()
    }

    @Test
    fun `test invalid firstMessageDeliveriesWeight is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipTopicScoreParams.builder()
                .firstMessageDeliveriesWeight(-0.01)
                .build()
        }
        assertEquals("firstMessageDeliveriesWeight should be >= 0", exception.message)
    }

    @Test
    fun `test valid meshMessageDeliveriesWeight`() {
        GossipTopicScoreParams.builder()
            .meshMessageDeliveriesWeight(-0.01)
            .build()
    }

    @Test
    fun `test invalid meshMessageDeliveriesWeight is positive`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipTopicScoreParams.builder()
                .meshMessageDeliveriesWeight(0.01)
                .build()
        }
        assertEquals("meshMessageDeliveriesWeight should be <= 0", exception.message)
    }

    @Test
    fun `test valid meshMessageDeliveriesThreshold and meshMessageDeliveriesCap`() {
        GossipTopicScoreParams.builder()
            .meshMessageDeliveriesThreshold(0.01)
            .meshMessageDeliveriesCap(0.01)
            .build()
    }

    @Test
    fun `test invalid meshMessageDeliveriesThreshold is negative`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipTopicScoreParams.builder()
                .meshMessageDeliveriesThreshold(-0.01)
                .build()
        }
        assertEquals("meshMessageDeliveriesThreshold should be >= 0", exception.message)
    }

    @Test
    fun `test invalid meshMessageDeliveriesCap is less than meshMessageDeliveriesThreshold`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipTopicScoreParams.builder()
                .meshMessageDeliveriesThreshold(0.01)
                .meshMessageDeliveriesCap(-0.01)
                .build()
        }
        assertEquals("meshMessageDeliveriesCap should be >= meshMessageDeliveriesThreshold", exception.message)
    }

    @Test
    fun `test valid meshFailurePenaltyWeight`() {
        GossipTopicScoreParams.builder()
            .meshFailurePenaltyWeight(-0.01)
            .build()
    }

    @Test
    fun `test invalid meshFailurePenaltyWeight is positive`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipTopicScoreParams.builder()
                .meshFailurePenaltyWeight(0.01)
                .build()
        }
        assertEquals("meshFailurePenaltyWeight should be <= 0", exception.message)
    }

    @Test
    fun `test valid invalidMessageDeliveriesWeight`() {
        GossipTopicScoreParams.builder()
            .invalidMessageDeliveriesWeight(-0.01)
            .build()
    }

    @Test
    fun `test invalid invalidMessageDeliveriesWeight is positive`() {
        val exception = assertThrows<IllegalArgumentException> {
            GossipTopicScoreParams.builder()
                .invalidMessageDeliveriesWeight(0.01)
                .build()
        }
        assertEquals("invalidMessageDeliveriesWeight should be <= 0", exception.message)
    }
}
