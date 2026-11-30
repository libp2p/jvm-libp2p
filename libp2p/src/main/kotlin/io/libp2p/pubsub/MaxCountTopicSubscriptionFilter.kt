package io.libp2p.pubsub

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

        // Subscriptions are applied in order, so only the last entry for a topic decides
        // whether the peer ends up subscribed to it.
        val lastActions = HashMap<Topic, Boolean>()
        filteredSubscriptions.forEach { lastActions[it.topic] = it.subscribe }

        var subscribedDelta = 0
        lastActions.forEach { (topic, subscribe) ->
            val currentlySubscribed = currentlySubscribedTopics.contains(topic)
            if (subscribe && !currentlySubscribed) subscribedDelta++
            if (!subscribe && currentlySubscribed) subscribedDelta--
        }

        if (currentlySubscribedTopics.size + subscribedDelta > maxSubscribedTopics) {
            throw InvalidMessageException("Too many subscribed topics")
        }
        return filteredSubscriptions
    }
}
