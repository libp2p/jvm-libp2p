package io.libp2p.pubsub

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MaxSubscribedTopicsTopicSubscriptionFilterTest {

    private val filter =
        MaxSubscribedTopicsTopicSubscriptionFilter(10, MaxCountTopicSubscriptionFilterTest.AllowPrefixedTopicSubscriptionFilter())

    private val atLimit = (1..10).map { "allow_$it" }

    @Test
    fun `allow requests within the limit`() {
        val subscriptions = listOf(
            PubsubSubscription("allow_8", true),
            PubsubSubscription("allow_9", true),
            PubsubSubscription("allow_10", true),
        )
        val result = filter.filterIncomingSubscriptions(subscriptions, atLimit.take(7))
        assertThat(result).isEqualTo(subscriptions)
    }

    @Test
    fun `ignore the new topics over the limit and keep the first ones`() {
        val result = filter.filterIncomingSubscriptions(
            listOf(
                PubsubSubscription("allow_9", true),
                PubsubSubscription("allow_10", true),
                PubsubSubscription("allow_11", true),
                PubsubSubscription("allow_12", true),
            ),
            atLimit.take(8)
        )
        assertThat(result).isEqualTo(
            listOf(PubsubSubscription("allow_9", true), PubsubSubscription("allow_10", true))
        )
    }

    @Test
    fun `ignore every new topic when the peer is at the limit`() {
        val result = filter.filterIncomingSubscriptions(
            listOf(PubsubSubscription("allow_11", true), PubsubSubscription("allow_12", true)),
            atLimit
        )
        assertThat(result).isEmpty()
    }

    @Test
    fun `accept unsubscribes when the peer is at the limit`() {
        val subscriptions = listOf(PubsubSubscription("allow_1", false), PubsubSubscription("allow_2", false))
        val result = filter.filterIncomingSubscriptions(subscriptions, atLimit)
        assertThat(result).isEqualTo(subscriptions)
    }

    @Test
    fun `unsubscribes make room for new topics wherever they are in the request`() {
        val result = filter.filterIncomingSubscriptions(
            listOf(
                PubsubSubscription("allow_11", true),
                PubsubSubscription("allow_12", true),
                PubsubSubscription("allow_13", true),
                PubsubSubscription("allow_1", false),
                PubsubSubscription("allow_2", false),
            ),
            atLimit
        )
        assertThat(result).isEqualTo(
            listOf(
                PubsubSubscription("allow_1", false),
                PubsubSubscription("allow_2", false),
                PubsubSubscription("allow_11", true),
                PubsubSubscription("allow_12", true),
            )
        )
    }

    @Test
    fun `resubscribing does not make room for new topics`() {
        val result = filter.filterIncomingSubscriptions(
            listOf(
                PubsubSubscription("allow_1", false),
                PubsubSubscription("allow_1", true),
                PubsubSubscription("allow_11", true),
            ),
            atLimit
        )
        assertThat(result).isEmpty()
    }

    @Test
    fun `return nothing for new topics the same request unsubscribes from`() {
        val result = filter.filterIncomingSubscriptions(
            (11..20).map { PubsubSubscription("allow_$it", true) } +
                (11..20).map { PubsubSubscription("allow_$it", false) },
            atLimit.take(5)
        )
        assertThat(result).isEmpty()
    }

    @Test
    fun `keep the new topics in the order the request first mentions them`() {
        val result = filter.filterIncomingSubscriptions(
            listOf(
                PubsubSubscription("allow_11", true),
                PubsubSubscription("allow_12", true),
                PubsubSubscription("allow_11", false),
                PubsubSubscription("allow_11", true),
            ),
            atLimit.take(9)
        )
        assertThat(result).isEqualTo(listOf(PubsubSubscription("allow_11", true)))
    }

    @Test
    fun `count a topic repeated in one request once`() {
        val result = filter.filterIncomingSubscriptions(
            listOf(
                PubsubSubscription("allow_10", true),
                PubsubSubscription("allow_10", true),
                PubsubSubscription("allow_10", true),
            ),
            atLimit.take(9)
        )
        assertThat(result).isEqualTo(listOf(PubsubSubscription("allow_10", true)))
    }

    @Test
    fun `apply the delegate filter before counting`() {
        val result = filter.filterIncomingSubscriptions(
            listOf(
                PubsubSubscription("nope_1", true),
                PubsubSubscription("nope_2", true),
                PubsubSubscription("allow_10", true),
                PubsubSubscription("allow_11", true),
            ),
            atLimit.take(9)
        )
        assertThat(result).isEqualTo(listOf(PubsubSubscription("allow_10", true)))
    }

    @Test
    fun `allow requests without subscriptions`() {
        assertThat(filter.filterIncomingSubscriptions(listOf(), atLimit)).isEmpty()
    }

    @Test
    fun `accept only unsubscribes from a peer already over the limit`() {
        val overLimit = (1..12).map { "allow_$it" }
        val result = filter.filterIncomingSubscriptions(
            listOf(PubsubSubscription("allow_1", false), PubsubSubscription("allow_13", true)),
            overLimit
        )
        assertThat(result).isEqualTo(listOf(PubsubSubscription("allow_1", false)))
    }

    @Test
    fun `delegate canSubscribe`() {
        assertThat(filter.canSubscribe("allow_1")).isTrue()
        assertThat(filter.canSubscribe("nope_1")).isFalse()
    }
}
