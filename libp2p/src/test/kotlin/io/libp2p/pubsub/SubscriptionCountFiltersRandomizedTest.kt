package io.libp2p.pubsub

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.random.Random

/**
 * The count filters return a reordered subset of a request instead of the request itself.
 * These tests compare what a router ends up with against applying the request as it came.
 */
internal class SubscriptionCountFiltersRandomizedTest {

    private val random = Random(552)
    private val topics = (0 until 12).map { "topic-$it" }
    private val allowAll = TopicSubscriptionFilter.AllowAllTopicSubscriptionFilter()

    @Test
    fun `max count filter leaves the same topics as the request when it is within the limit`() {
        val filter = MaxCountTopicSubscriptionFilter(Int.MAX_VALUE, topics.size, allowAll)

        repeat(ITERATIONS) {
            val current = randomTopics()
            val request = randomRequest()

            val result = filter.filterIncomingSubscriptions(request, current)

            assertThat(apply(result, current)).describedAs("%s on %s", request, current)
                .isEqualTo(apply(request, current))
            assertOnlyChanges(result, current)
        }
    }

    @Test
    fun `max count filter rejects exactly the requests that end over the limit`() {
        val limit = 6
        val filter = MaxCountTopicSubscriptionFilter(Int.MAX_VALUE, limit, allowAll)

        repeat(ITERATIONS) {
            val current = randomTopics(limit)
            val request = randomRequest()
            val expected = apply(request, current)

            if (expected.size > limit) {
                assertThrows<InvalidMessageException> { filter.filterIncomingSubscriptions(request, current) }
            } else {
                val result = filter.filterIncomingSubscriptions(request, current)
                assertThat(apply(result, current)).describedAs("%s on %s", request, current).isEqualTo(expected)
            }
        }
    }

    @Test
    fun `max subscribed topics filter keeps the peer's topics and fills the room left with new ones`() {
        val limit = 6
        val filter = MaxSubscribedTopicsTopicSubscriptionFilter(limit, allowAll)

        repeat(ITERATIONS) {
            val current = randomTopics(limit)
            val request = randomRequest()
            val unlimited = apply(request, current)
            val kept = unlimited.intersect(current)

            val result = filter.filterIncomingSubscriptions(request, current)
            val applied = apply(result, current)

            assertThat(applied.containsAll(kept)).describedAs("%s on %s keeps %s", request, current, kept).isTrue()
            assertThat(unlimited.containsAll(applied)).describedAs("%s on %s adds only its topics", request, current).isTrue()
            assertThat(applied.size).describedAs("%s on %s", request, current).isEqualTo(minOf(unlimited.size, limit))
            assertOnlyChanges(result, current)
            assertThat(peakSize(result, current)).isLessThanOrEqualTo(limit)
        }
    }

    /** What a router does with the subscriptions a filter returns. */
    private fun apply(subscriptions: Collection<PubsubSubscription>, current: Set<Topic>): Set<Topic> {
        val result = current.toMutableSet()
        subscriptions.forEach { if (it.subscribe) result += it.topic else result -= it.topic }
        return result
    }

    private fun peakSize(subscriptions: Collection<PubsubSubscription>, current: Set<Topic>): Int {
        val result = current.toMutableSet()
        return subscriptions.maxOfOrNull {
            if (it.subscribe) result += it.topic else result -= it.topic
            result.size
        } ?: current.size
    }

    private fun assertOnlyChanges(result: Collection<PubsubSubscription>, current: Set<Topic>) {
        assertThat(result.map { it.topic }).doesNotHaveDuplicates()
        assertThat(result).allMatch { it.subscribe != (it.topic in current) }
        assertThat(result.dropWhile { !it.subscribe }).allMatch { it.subscribe }
    }

    private fun randomTopics(maxSize: Int = topics.size): Set<Topic> =
        topics.shuffled(random).take(random.nextInt(maxSize + 1)).toSet()

    private fun randomRequest(): List<PubsubSubscription> =
        List(random.nextInt(30)) { PubsubSubscription(topics.random(random), random.nextBoolean()) }

    companion object {
        private const val ITERATIONS = 5000
    }
}
