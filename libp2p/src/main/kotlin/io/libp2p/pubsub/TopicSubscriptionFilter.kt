package io.libp2p.pubsub

const val DEFAULT_MAX_SUBSCRIBED_TOPICS = 1000
const val DEFAULT_MAX_TOPIC_LENGTH = 256

/**
 * The filter a router applies to remote subscriptions unless another one is supplied.
 *
 * A router remembers every topic a peer is subscribed to for as long as that peer stays
 * connected, so the default bounds what one peer can make it keep: at most
 * [DEFAULT_MAX_SUBSCRIBED_TOPICS] topics, each at most [DEFAULT_MAX_TOPIC_LENGTH] characters.
 * Topics over the length limit are ignored. An RPC that would take the peer over the topic
 * limit is dropped as a whole.
 *
 * There is no separate limit on the subscriptions in one RPC. Peers announce all their
 * subscriptions in a single RPC when a stream opens and may batch later changes, so only the
 * resulting number of topics is bounded.
 *
 * Only remote subscriptions are checked. A local subscription to a topic longer than the
 * limit is accepted, but peers running this default will ignore it.
 *
 * Applications that know their topics should pass a stricter filter, such as
 * [AllowlistTopicSubscriptionFilter] wrapped in [MaxCountTopicSubscriptionFilter].
 */
fun defaultTopicSubscriptionFilter(): TopicSubscriptionFilter =
    MaxCountTopicSubscriptionFilter(
        Int.MAX_VALUE,
        DEFAULT_MAX_SUBSCRIBED_TOPICS,
        MaxTopicLengthTopicSubscriptionFilter(DEFAULT_MAX_TOPIC_LENGTH)
    )

interface TopicSubscriptionFilter {

    fun canSubscribe(topic: Topic): Boolean

    fun filterIncomingSubscriptions(
        subscriptions: Collection<PubsubSubscription>,
        currentlySubscribedTopics: Collection<Topic>
    ): Collection<PubsubSubscription> {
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
