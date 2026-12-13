package io.libp2p.pubsub

const val DEFAULT_MAX_SUBSCRIBED_TOPICS = 1000
const val DEFAULT_MAX_TOPIC_LENGTH = 256

/**
 * The filter a router applies to remote subscriptions unless another one is supplied.
 *
 * A router remembers every topic a peer is subscribed to for as long as that peer stays
 * connected, so the default bounds what one peer can make it keep: at most
 * [DEFAULT_MAX_SUBSCRIBED_TOPICS] topics, each at most [DEFAULT_MAX_TOPIC_LENGTH] characters.
 * Subscriptions over either limit are ignored and the rest of the RPC is processed as usual,
 * so a peer announcing more topics than the limit keeps the first ones however it splits the
 * announcement across RPCs. Unsubscribes are different: one makes room for a new topic in the
 * same RPC or a later one, not in an earlier one.
 *
 * The filter has no separate limit on the subscriptions in one RPC. Peers announce all their
 * subscriptions in a single RPC when a stream opens and may batch later changes, so only the
 * resulting number of topics is bounded. The router's own limits on an RPC still apply before
 * the filter sees it: a gossip router drops a whole RPC whose control data is over
 * [io.libp2p.pubsub.gossip.GossipParams.maxControlMessageSize], which with the defaults
 * happens a little under 1000 topics of the maximum length.
 *
 * The length is counted in UTF-16 code units ([String.length]), because that is what bounds
 * the heap a kept topic takes: two bytes per unit at most, whatever its size on the wire.
 * A unit is one to three bytes of UTF-8, so the longest topic accepted is 256 bytes on the
 * wire when it is ASCII and up to 768 bytes otherwise. Other implementations may accept
 * longer topics, so an application whose topic names can get close to the limit should pass
 * its own filter.
 *
 * Only remote subscriptions are checked. A local subscription to a topic longer than the
 * limit is accepted, but this router ignores every remote subscription to that topic, so it
 * never learns which peers are subscribed to it, and peers running this default ignore ours.
 * The router logs a warning when that happens.
 *
 * Applications that know their topics should pass a stricter filter, such as
 * [AllowlistTopicSubscriptionFilter] wrapped in [MaxCountTopicSubscriptionFilter].
 */
fun defaultTopicSubscriptionFilter(): TopicSubscriptionFilter =
    MaxSubscribedTopicsTopicSubscriptionFilter(
        DEFAULT_MAX_SUBSCRIBED_TOPICS,
        MaxTopicLengthTopicSubscriptionFilter(DEFAULT_MAX_TOPIC_LENGTH)
    )

interface TopicSubscriptionFilter {

    /**
     * Whether remote subscriptions to [topic] are accepted. A router also checks the topics the
     * local node subscribes to and logs a warning for one that is not accepted, because it will
     * not learn which peers are subscribed to that topic. A filter that overrides
     * [filterIncomingSubscriptions] has to answer the same way here, or that warning is wrong.
     */
    fun canSubscribe(topic: Topic): Boolean

    fun filterIncomingSubscriptions(
        subscriptions: Collection<PubsubSubscription>,
        currentlySubscribedTopics: Collection<Topic>
    ): Collection<PubsubSubscription> {
        // The router calls this for every inbound RPC and most carry no subscriptions.
        if (subscriptions.isEmpty()) return subscriptions
        return subscriptions.filter { canSubscribe(it.topic) }
    }

    class AllowAllTopicSubscriptionFilter : TopicSubscriptionFilter {
        override fun canSubscribe(topic: Topic): Boolean = true
        override fun filterIncomingSubscriptions(
            subscriptions: Collection<PubsubSubscription>,
            currentlySubscribedTopics: Collection<Topic>
        ): Collection<PubsubSubscription> = subscriptions
    }
}
