package io.libp2p.pubsub

/**
 * The entries of a request that change which topics a peer is subscribed to.
 *
 * A router applies the entries of a request in order, so the last entry for a topic decides
 * whether the peer ends up subscribed to it, and that entry only matters if the peer is not
 * in that state already. Each topic is in at most one of the two lists, in the order the
 * request first mentions it.
 */
internal class SubscriptionChanges(
    val unsubscribes: List<PubsubSubscription>,
    val subscribes: List<PubsubSubscription>
) {
    companion object {
        fun of(
            subscriptions: Collection<PubsubSubscription>,
            currentlySubscribedTopics: Collection<Topic>
        ): SubscriptionChanges {
            val lastEntries = LinkedHashMap<Topic, PubsubSubscription>()
            subscriptions.forEach { lastEntries[it.topic] = it }

            val unsubscribes = ArrayList<PubsubSubscription>()
            val subscribes = ArrayList<PubsubSubscription>()
            lastEntries.values.forEach {
                val currentlySubscribed = currentlySubscribedTopics.contains(it.topic)
                if (it.subscribe && !currentlySubscribed) subscribes += it
                if (!it.subscribe && currentlySubscribed) unsubscribes += it
            }
            return SubscriptionChanges(unsubscribes, subscribes)
        }
    }
}
