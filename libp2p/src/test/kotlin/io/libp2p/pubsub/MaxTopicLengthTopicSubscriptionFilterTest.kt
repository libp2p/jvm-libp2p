package io.libp2p.pubsub

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MaxTopicLengthTopicSubscriptionFilterTest {

    private val filter = MaxTopicLengthTopicSubscriptionFilter(8)

    @Test
    fun `allow topics up to the limit`() {
        assertThat(filter.canSubscribe("")).isTrue()
        assertThat(filter.canSubscribe("a".repeat(7))).isTrue()
        assertThat(filter.canSubscribe("a".repeat(8))).isTrue()
    }

    @Test
    fun `reject topics over the limit`() {
        assertThat(filter.canSubscribe("a".repeat(9))).isFalse()
    }

    @Test
    fun `filter only the subscriptions over the limit`() {
        val result = filter.filterIncomingSubscriptions(
            listOf(
                PubsubSubscription("short", true),
                PubsubSubscription("a".repeat(9), true),
                PubsubSubscription("b".repeat(9), false),
                PubsubSubscription("other", false),
            ),
            listOf()
        )
        assertThat(result).isEqualTo(listOf(PubsubSubscription("short", true), PubsubSubscription("other", false)))
    }
}
