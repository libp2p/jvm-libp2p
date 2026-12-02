package io.libp2p.pubsub;

import static org.assertj.core.api.Assertions.assertThat;

import io.libp2p.pubsub.flood.FloodRouter;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.Test;

/**
 * Java applications pass a filter as a lambda or a method reference, so the interface has to stay a
 * functional interface and the filters have to keep constructors Java can call.
 */
public class TopicSubscriptionFilterJavaTest {

  private static final List<PubsubSubscription> REQUEST =
      List.of(
          new PubsubSubscription("relevant-1", true),
          new PubsubSubscription("other", true),
          new PubsubSubscription("relevant-2", true));

  private static boolean isRelevantTopic(String topic) {
    return topic.startsWith("relevant");
  }

  @Test
  public void methodReferenceIsAFilter() {
    TopicSubscriptionFilter filter = TopicSubscriptionFilterJavaTest::isRelevantTopic;

    assertThat(filter.filterIncomingSubscriptions(REQUEST, List.of()))
        .containsExactly(
            new PubsubSubscription("relevant-1", true), new PubsubSubscription("relevant-2", true));
  }

  @Test
  public void methodReferenceCanBeWrappedInTheCountFilters() {
    TopicSubscriptionFilter maxCount =
        new MaxCountTopicSubscriptionFilter(5, 2, TopicSubscriptionFilterJavaTest::isRelevantTopic);
    TopicSubscriptionFilter maxSubscribedTopics =
        new MaxSubscribedTopicsTopicSubscriptionFilter(
            1, TopicSubscriptionFilterJavaTest::isRelevantTopic);

    assertThat(maxCount.filterIncomingSubscriptions(REQUEST, List.of()))
        .containsExactly(
            new PubsubSubscription("relevant-1", true), new PubsubSubscription("relevant-2", true));
    assertThat(maxSubscribedTopics.filterIncomingSubscriptions(REQUEST, List.of()))
        .containsExactly(new PubsubSubscription("relevant-1", true));
  }

  @Test
  public void defaultFilterAndFloodRouterConstructorsAreCallable() {
    TopicSubscriptionFilter defaultFilter =
        TopicSubscriptionFilterKt.defaultTopicSubscriptionFilter();
    ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
    try {
      assertThat(defaultFilter.canSubscribe("topic")).isTrue();
      assertThat(new FloodRouter(executor)).isNotNull();
      assertThat(new FloodRouter(executor, TopicSubscriptionFilterJavaTest::isRelevantTopic))
          .isNotNull();
    } finally {
      executor.shutdownNow();
    }
  }
}
