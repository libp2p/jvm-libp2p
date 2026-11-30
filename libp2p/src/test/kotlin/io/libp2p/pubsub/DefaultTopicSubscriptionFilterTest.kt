package io.libp2p.pubsub

import io.libp2p.pubsub.flood.FloodRouter
import io.libp2p.pubsub.gossip.builders.GossipRouterBuilder
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import pubsub.pb.Rpc
import java.util.concurrent.TimeUnit

/**
 * Routers built without an explicit [TopicSubscriptionFilter] must bound the subscriptions
 * they keep for a remote peer.
 */
class DefaultTopicSubscriptionFilterTest {

    private val fuzz = DeterministicFuzz()

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `subscriptions kept for a peer are capped across RPCs`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer = connectPeer(router)

        val sent = DEFAULT_MAX_SUBSCRIBED_TOPICS + 500
        repeat(sent) { peer.send(subscribe(topic(it))) }

        assertThat(topicsOf(router, peer)).hasSize(DEFAULT_MAX_SUBSCRIBED_TOPICS)
    }

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `RPC with more subscriptions than the per-peer limit is dropped`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer = connectPeer(router)

        peer.send(subscribe((0..DEFAULT_MAX_SUBSCRIBED_TOPICS).map { topic(it) }))

        assertThat(topicsOf(router, peer)).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `peer announcing all its topics in one RPC is accepted up to the limit`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer = connectPeer(router)
        val topics = (0 until DEFAULT_MAX_SUBSCRIBED_TOPICS).map { topic(it) }

        peer.send(subscribe(topics))

        assertThat(topicsOf(router, peer)).containsExactlyInAnyOrderElementsOf(topics)
    }

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `unsubscribing makes room for new topics`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer = connectPeer(router)
        peer.send(subscribe((0 until DEFAULT_MAX_SUBSCRIBED_TOPICS).map { topic(it) }))

        peer.send(subscribe(listOf(topic(0), topic(1)), subscribe = false))
        peer.send(subscribe(listOf("new-1", "new-2")))

        val expected = (2 until DEFAULT_MAX_SUBSCRIBED_TOPICS).map { topic(it) } + listOf("new-1", "new-2")
        assertThat(topicsOf(router, peer)).containsExactlyInAnyOrderElementsOf(expected)
    }

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `peer at the limit can replace all its topics in one RPC`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer = connectPeer(router)
        val oldTopics = (0 until DEFAULT_MAX_SUBSCRIBED_TOPICS).map { topic(it) }
        val newTopics = (0 until DEFAULT_MAX_SUBSCRIBED_TOPICS).map { "new-$it" }
        peer.send(subscribe(oldTopics))

        val unsubscribes = oldTopics.map { Rpc.RPC.SubOpts.newBuilder().setTopicid(it).setSubscribe(false).build() }
        val subscribes = newTopics.map { Rpc.RPC.SubOpts.newBuilder().setTopicid(it).setSubscribe(true).build() }
        peer.send(Rpc.RPC.newBuilder().addAllSubscriptions(unsubscribes + subscribes).build())

        assertThat(topicsOf(router, peer)).containsExactlyInAnyOrderElementsOf(newTopics)
    }

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `peer at the limit can subscribe before unsubscribing in one RPC`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer = connectPeer(router)
        val topics = (0 until DEFAULT_MAX_SUBSCRIBED_TOPICS).map { topic(it) }
        peer.send(subscribe(topics))

        val subscribes = listOf("new-1", "new-2").map {
            Rpc.RPC.SubOpts.newBuilder().setTopicid(it).setSubscribe(true).build()
        }
        val unsubscribes = listOf(topic(0), topic(1)).map {
            Rpc.RPC.SubOpts.newBuilder().setTopicid(it).setSubscribe(false).build()
        }
        peer.send(Rpc.RPC.newBuilder().addAllSubscriptions(subscribes + unsubscribes).build())

        val expected = topics.drop(2) + listOf("new-1", "new-2")
        assertThat(topicsOf(router, peer)).containsExactlyInAnyOrderElementsOf(expected)
    }

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `topics over the length limit do not count towards the topic limit`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer = connectPeer(router)
        val topics = (0 until DEFAULT_MAX_SUBSCRIBED_TOPICS).map { topic(it) }
        val tooLong = (0 until 5).map { "$it".repeat(DEFAULT_MAX_TOPIC_LENGTH + 1) }

        peer.send(subscribe(tooLong + topics))

        assertThat(topicsOf(router, peer)).containsExactlyInAnyOrderElementsOf(topics)
    }

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `subscriptions are released when the peer disconnects`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer = fuzz.createMockRouter()
        val connection = peer.connect(router)
        peer.send(subscribe((0 until DEFAULT_MAX_SUBSCRIBED_TOPICS).map { topic(it) }))

        connection.disconnect()

        assertThat(topicsOf(router, peer)).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `resubscribing in the same RPC does not make room for new topics`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer = connectPeer(router)
        val topics = (0 until DEFAULT_MAX_SUBSCRIBED_TOPICS).map { topic(it) }
        peer.send(subscribe(topics))

        val unsubscribes = topics.map { Rpc.RPC.SubOpts.newBuilder().setTopicid(it).setSubscribe(false).build() }
        val resubscribes = topics.map { Rpc.RPC.SubOpts.newBuilder().setTopicid(it).setSubscribe(true).build() }
        val extra = Rpc.RPC.SubOpts.newBuilder().setTopicid("one-too-many").setSubscribe(true).build()
        peer.send(Rpc.RPC.newBuilder().addAllSubscriptions(unsubscribes + resubscribes + extra).build())

        assertThat(topicsOf(router, peer)).containsExactlyInAnyOrderElementsOf(topics)
    }

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `topics over the length limit are ignored`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer = connectPeer(router)
        val longest = "a".repeat(DEFAULT_MAX_TOPIC_LENGTH)
        val tooLong = "b".repeat(DEFAULT_MAX_TOPIC_LENGTH + 1)

        peer.send(subscribe(listOf("short", tooLong, longest)))

        assertThat(topicsOf(router, peer)).containsExactlyInAnyOrder("short", longest)
    }

    @ParameterizedTest
    @EnumSource(RouterType::class)
    fun `limit is per peer`(routerType: RouterType) {
        val router = routerType.create(fuzz)
        val peer1 = connectPeer(router)
        val peer2 = connectPeer(router)
        val topics = (0 until DEFAULT_MAX_SUBSCRIBED_TOPICS).map { topic(it) }

        peer1.send(subscribe(topics))
        peer1.send(subscribe("one-too-many"))
        peer2.send(subscribe(topics))

        assertThat(topicsOf(router, peer1)).containsExactlyInAnyOrderElementsOf(topics)
        assertThat(topicsOf(router, peer2)).containsExactlyInAnyOrderElementsOf(topics)
    }

    @Test
    fun `allow-all filter can still be configured explicitly`() {
        val router = fuzz.createTestGossipRouter {
            GossipRouterBuilder(
                subscriptionTopicSubscriptionFilter = TopicSubscriptionFilter.AllowAllTopicSubscriptionFilter()
            )
        }
        val peer = connectPeer(router)

        val sent = DEFAULT_MAX_SUBSCRIBED_TOPICS + 500
        repeat(sent) { peer.send(subscribe(topic(it))) }

        assertThat(topicsOf(router, peer)).hasSize(sent)
    }

    @Test
    fun `flood router accepts an explicit filter`() {
        val maxTopicLength = DEFAULT_MAX_TOPIC_LENGTH * 2
        val router = fuzz.createTestRouter { executor, _, _ ->
            FloodRouter(executor, MaxTopicLengthTopicSubscriptionFilter(maxTopicLength))
        }
        val peer = connectPeer(router)
        val longTopic = "a".repeat(maxTopicLength)

        peer.send(subscribe(listOf(longTopic, longTopic + "a")))

        assertThat(topicsOf(router, peer)).containsExactly(longTopic)
    }

    private fun connectPeer(router: TestRouter): TestRouter =
        fuzz.createMockRouter().also { it.connect(router) }

    private fun TestRouter.send(rpc: Rpc.RPC) = (router as MockRouter).sendToSingle(rpc)

    private fun topicsOf(router: TestRouter, peer: TestRouter): Set<Topic> =
        router.router.getPeerTopics().get(5, TimeUnit.SECONDS)[peer.peerId] ?: emptySet()

    private fun topic(i: Int) = "topic-$i"

    private fun subscribe(topic: Topic) = subscribe(listOf(topic))

    private fun subscribe(topics: List<Topic>, subscribe: Boolean = true): Rpc.RPC =
        Rpc.RPC.newBuilder()
            .addAllSubscriptions(
                topics.map { Rpc.RPC.SubOpts.newBuilder().setTopicid(it).setSubscribe(subscribe).build() }
            )
            .build()

    enum class RouterType(val create: (DeterministicFuzz) -> TestRouter) {
        GOSSIP({ it.createTestGossipRouter { GossipRouterBuilder() } }),
        FLOOD({ it.createFloodRouter() })
    }
}
