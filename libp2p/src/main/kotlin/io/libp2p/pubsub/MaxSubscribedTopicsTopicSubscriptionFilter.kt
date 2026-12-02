package io.libp2p.pubsub

/**
 * Keeps a peer to at most [maxSubscribedTopics] topics by ignoring the subscriptions that would
 * take it over. The rest of the request is accepted, so a peer announcing more topics than the
 * limit keeps the first ones however it splits them across requests.
 * [MaxCountTopicSubscriptionFilter] rejects the whole request instead.
 *
 * Unsubscribes in a request make room for its new topics wherever they are in the request,
 * but not for new topics an earlier request already had ignored. When there is not enough
 * room, the new topics the request mentions first are kept.
 *
 * Only the entries that change the peer's topics are returned, unsubscribes first, so the peer
 * is never over the limit while the result is applied.
 */
class MaxSubscribedTopicsTopicSubscriptionFilter(
    private val maxSubscribedTopics: Int,
    private val delegateFilter: TopicSubscriptionFilter
) : TopicSubscriptionFilter {
    override fun canSubscribe(topic: Topic): Boolean =
        delegateFilter.canSubscribe(topic)

    override fun filterIncomingSubscriptions(
        subscriptions: Collection<PubsubSubscription>,
        currentlySubscribedTopics: Collection<Topic>
    ): Collection<PubsubSubscription> {
        val filteredSubscriptions =
            delegateFilter.filterIncomingSubscriptions(subscriptions, currentlySubscribedTopics)
        // The router calls this for every inbound RPC and most carry no subscriptions.
        if (filteredSubscriptions.isEmpty()) return filteredSubscriptions

        val changes = SubscriptionChanges.of(filteredSubscriptions, currentlySubscribedTopics)
        val room = maxSubscribedTopics - (currentlySubscribedTopics.size - changes.unsubscribes.size)
        return changes.unsubscribes + changes.subscribes.take(room.coerceAtLeast(0))
    }
}
