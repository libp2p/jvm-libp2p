package io.libp2p.pubsub

/**
 * Ignores subscriptions to topics longer than [maxTopicLength] characters. The length is
 * [String.length], which is never more than the topic's UTF-8 size on the wire.
 */
class MaxTopicLengthTopicSubscriptionFilter(private val maxTopicLength: Int) : TopicSubscriptionFilter {
    override fun canSubscribe(topic: Topic): Boolean = topic.length <= maxTopicLength
}
