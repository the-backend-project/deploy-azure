package com.github.thxmasj.backend.deploy;

import java.util.Map;

/// A function whose Kafka trigger consumes the records of an event hub, a topic to Kafka, and delivers them to the
/// application. The Functions host sends each invocation to the application as a `POST` to the function's name, which
/// `KafkaTriggerFilter` of [transport-kafka](https://github.com/the-backend-project/transport-kafka) answers, with the
/// same name given to its `function(..)`.
///
/// The trigger consumes from Event Hubs with the brokers and the connection string in the app settings
/// [#BROKERS_SETTING] and [#CONNECTION_STRING_SETTING], which [EventHubsAccess#triggerEnvironment()] gives. The host
/// needs the settings of [#HOST_EXTENSIONS].
///
/// @param function name of the function, and the path the host posts its invocations to: a letter, then letters,
///     digits, `_` and `-`
/// @param topic event hub whose records the function consumes
/// @param consumerGroup Kafka consumer group the host consumes in, which Event Hubs creates when it is first used
public record KafkaTrigger(String function, String topic, String consumerGroup) {

  /// The app setting with the bootstrap servers of Event Hubs, which the triggers consume from
  static final String BROKERS_SETTING = "EVENTHUBS_KAFKA_BROKERS";
  /// The app setting with the connection string of Event Hubs, which the triggers authenticate with
  static final String CONNECTION_STRING_SETTING = "EVENTHUBS_CONNECTION_STRING";

  /// The settings of the Kafka extension of the host, for [FunctionsAppArgs.Functions#hostExtensions()]. By default the host
  /// commits the offsets of an invocation which failed, and its records are lost. That is turned off, so that the host
  /// delivers the records again until the application has processed them, as `KafkaTriggerFilter` expects.
  /// `commitOnFailure` and `maxRetries` are settings of version 4.3.0 or later of the extension, in the extension
  /// bundle 4.x.
  public static final Map<String, String> HOST_EXTENSIONS = Map.of("kafka", """
      {
        "commitOnFailure": false,
        "maxRetries": -1
      }""");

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

  /// The function, for [FunctionsAppArgs.Functions#definitions()]. It consumes from Event Hubs with SASL `PLAIN`, the user name
  /// `$ConnectionString` and the connection string as the password. The host gives the application every record as
  /// JSON with its position, key and headers (`dataType` `string`), in batches (`cardinality` `MANY`), as
  /// `KafkaTriggerFilter` takes them. The host retries an invocation which failed without end, with a backoff of up to
  /// a minute, as it retries at once otherwise.
  public FunctionDefinition definition() {
    return new FunctionDefinition(function, """
        {
          "bindings": [
            {
              "type": "kafkaTrigger",
              "direction": "in",
              "name": "records",
              "topic": "%s",
              "brokerList": "%%%s%%",
              "consumerGroup": "%s",
              "protocol": "saslSsl",
              "authenticationMode": "plain",
              "username": "$ConnectionString",
              "password": "%%%s%%",
              "dataType": "string",
              "cardinality": "MANY"
            }
          ],
          "retry": {
            "strategy": "exponentialBackoff",
            "maxRetryCount": -1,
            "minimumInterval": "00:00:01",
            "maximumInterval": "00:01:00"
          }
        }
        """.formatted(topic, BROKERS_SETTING, consumerGroup, CONNECTION_STRING_SETTING));
  }

}
