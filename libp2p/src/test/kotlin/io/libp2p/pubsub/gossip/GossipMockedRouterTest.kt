package io.libp2p.pubsub.gossip

import io.libp2p.core.pubsub.PubsubApi
import io.libp2p.pubsub.PubsubProtocol
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThatCode
import org.junit.jupiter.api.Test

/**
 * Users like Teku build [Gossip] around a mocked [GossipRouter] in their tests, where any router
 * state the constructor reads but the test doesn't stub comes back as null.
 */
class GossipMockedRouterTest {

    @Test
    fun `gossip can be built around a router whose time supplier is not stubbed`() {
        val router = mockk<GossipRouter>(relaxUnitFun = true)
        every { router.protocol } returns PubsubProtocol.Gossip_V_1_2

        assertThatCode { Gossip(router, mockk<PubsubApi>()) }.doesNotThrowAnyException()
    }
}
