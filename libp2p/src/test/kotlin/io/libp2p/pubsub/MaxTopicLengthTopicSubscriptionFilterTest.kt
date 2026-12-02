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

    @Test
    fun `count UTF-16 code units, not bytes or code points`() {
        // 'é' is one code unit and two UTF-8 bytes
        assertThat(filter.canSubscribe("é".repeat(8))).isTrue()
        assertThat(filter.canSubscribe("é".repeat(9))).isFalse()
        // an emoji outside the BMP is two code units and four UTF-8 bytes
        assertThat(filter.canSubscribe("\uD83D\uDE00".repeat(4))).isTrue()
        assertThat(filter.canSubscribe("\uD83D\uDE00".repeat(4) + "a")).isFalse()
    }

    @Test
    fun `return a request without subscriptions as it is`() {
        val subscriptions = listOf<PubsubSubscription>()
        assertThat(filter.filterIncomingSubscriptions(subscriptions, listOf("a"))).isSameAs(subscriptions)
    }
}
