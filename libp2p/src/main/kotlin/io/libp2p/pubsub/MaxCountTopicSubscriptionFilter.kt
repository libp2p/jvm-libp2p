package io.libp2p.pubsub

/**
 * Rejects a request with more than [maxSubscriptionsPerRequest] subscriptions, or one that would
 * leave the peer subscribed to more than [maxSubscribedTopics] topics. A rejected request is
 * dropped as a whole, including any messages it carries.
 * [MaxSubscribedTopicsTopicSubscriptionFilter] ignores only the subscriptions over the limit.
 *
 * Only the entries that change the peer's topics are returned, unsubscribes first, so the peer
 * is never over the limit while the result is applied.
 */
class MaxCountTopicSubscriptionFilter(
    private val maxSubscriptionsPerRequest: Int,
    private val maxSubscribedTopics: Int,
    private val delegateFilter: TopicSubscriptionFilter
) : TopicSubscriptionFilter {
    override fun canSubscribe(topic: Topic): Boolean =
        delegateFilter.canSubscribe(topic)

    override fun filterIncomingSubscriptions(
        subscriptions: Collection<PubsubSubscription>,
        currentlySubscribedTopics: Collection<Topic>
    ): Collection<PubsubSubscription> {
        if (subscriptions.size > maxSubscriptionsPerRequest) {
            throw InvalidMessageException("Too many subscriptions per request")
        }
        val filteredSubscriptions =
            delegateFilter.filterIncomingSubscriptions(subscriptions, currentlySubscribedTopics)
        // The router calls this for every inbound RPC and most carry no subscriptions.
        if (filteredSubscriptions.isEmpty()) return filteredSubscriptions

        val changes = SubscriptionChanges.of(filteredSubscriptions, currentlySubscribedTopics)
        val subscribedTopics =
            currentlySubscribedTopics.size - changes.unsubscribes.size + changes.subscribes.size
        if (subscribedTopics > maxSubscribedTopics) {
            throw InvalidMessageException("Too many subscribed topics")
        }
        return changes.unsubscribes + changes.subscribes
    }
}
