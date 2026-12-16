package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Map;
import org.junit.jupiter.api.Test;

public class KafkaTriggerTest {

  @Test
  void theFunctionConsumesFromEventHubsAsKafkaTriggerFilterTakesTheRecords() {
    FunctionDefinition definition = new KafkaTrigger("orders", "shop.orders", "shop").definition();
    assertThat(definition.name()).isEqualTo("orders");
    JsonObject function = JsonParser.parseString(definition.functionJson()).getAsJsonObject();
    JsonObject binding = function.getAsJsonArray("bindings").get(0).getAsJsonObject();
    assertThat(binding.get("type").getAsString()).isEqualTo("kafkaTrigger");
    assertThat(binding.get("direction").getAsString()).isEqualTo("in");
    assertThat(binding.get("topic").getAsString()).isEqualTo("shop.orders");
    assertThat(binding.get("consumerGroup").getAsString()).isEqualTo("shop");
    assertThat(binding.get("brokerList").getAsString()).isEqualTo("%EVENTHUBS_KAFKA_BROKERS%");
    assertThat(binding.get("protocol").getAsString()).isEqualTo("saslSsl");
    assertThat(binding.get("authenticationMode").getAsString()).isEqualTo("plain");
    assertThat(binding.get("username").getAsString()).isEqualTo("$ConnectionString");
    assertThat(binding.get("password").getAsString()).isEqualTo("%EVENTHUBS_CONNECTION_STRING%");
    assertThat(binding.get("dataType").getAsString()).isEqualTo("string");
    assertThat(binding.get("cardinality").getAsString()).isEqualTo("MANY");
    JsonObject retry = function.getAsJsonObject("retry");
    assertThat(retry.get("strategy").getAsString()).isEqualTo("exponentialBackoff");
    assertThat(retry.get("maxRetryCount").getAsInt()).isEqualTo(-1);
  }

  @Test
  void theHostDeliversTheRecordsOfAFailedInvocationAgain() {
    JsonObject kafka = JsonParser.parseString(KafkaTrigger.HOST_EXTENSIONS.get("kafka")).getAsJsonObject();
    assertThat(kafka.get("commitOnFailure").getAsBoolean()).isFalse();
    assertThat(kafka.get("maxRetries").getAsInt()).isEqualTo(-1);
  }

  @Test
  void theConsumerGroupDefaultsToTheFunctionsName() {
    assertThat(KafkaTrigger.of(Map.of("function", "orders", "topic", "shop.orders")))
        .isEqualTo(new KafkaTrigger("orders", "shop.orders", "orders"));
    assertThat(KafkaTrigger.of(Map.of("function", "orders", "topic", "shop.orders", "consumerGroup", "shop")))
        .isEqualTo(new KafkaTrigger("orders", "shop.orders", "shop"));
  }

  @Test
  void namesWhichWouldBreakTheFunctionAreRefused() {
    assertThatThrownBy(() -> new KafkaTrigger("1orders", "orders", "orders"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new KafkaTrigger("orders/x", "orders", "orders"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new KafkaTrigger("orders", "orders\"", "orders"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new KafkaTrigger("orders", ".orders", "orders"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new KafkaTrigger("orders", "orders", "%SETTING%"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KafkaTrigger.of(Map.of("function", "orders")))
        .isInstanceOf(IllegalArgumentException.class);
  }

}
