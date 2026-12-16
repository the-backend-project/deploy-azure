package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

public class KafkaTriggerTest {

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
