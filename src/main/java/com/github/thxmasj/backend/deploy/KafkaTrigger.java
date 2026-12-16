package com.github.thxmasj.backend.deploy;

import java.util.Map;

/// A function of the function app whose Kafka trigger consumes the records of an event hub, a topic to Kafka. The
/// Functions host sends each invocation to the application as a `POST` to the function's name, which
/// `KafkaTriggerFilter` of [transport-kafka](https://github.com/the-backend-project/transport-kafka) answers, with the
/// same name given to its `function(..)`.
///
/// @param function name of the function, and the path the host posts its invocations to: a letter, then letters,
///     digits, `_` and `-`
/// @param topic event hub whose records the function consumes
/// @param consumerGroup Kafka consumer group the host consumes in, which Event Hubs creates when it is first used
public record KafkaTrigger(String function, String topic, String consumerGroup) {

  public KafkaTrigger {
    if (function == null || !function.matches("[A-Za-z][A-Za-z0-9_-]{0,127}"))
      throw new IllegalArgumentException("Function name must be a letter, then letters, digits, _ and -, but is "
          + function);
    if (topic == null || !topic.matches("[A-Za-z0-9]([A-Za-z0-9._-]{0,254}[A-Za-z0-9])?"))
      throw new IllegalArgumentException("Topic must be the name of an event hub, but is " + topic);
    if (consumerGroup == null || !consumerGroup.matches("[A-Za-z0-9._-]{1,255}"))
      throw new IllegalArgumentException("Consumer group must be letters, digits, ., _ and -, but is "
          + consumerGroup);
  }

  /// A trigger from the stack configuration, with the keys `function`, `topic` and `consumerGroup`, the last of which
  /// defaults to the function's name.
  static KafkaTrigger of(Map<String, String> config) {
    String function = config.get("function");
    return new KafkaTrigger(function, config.get("topic"), config.getOrDefault("consumerGroup", function));
  }

}
