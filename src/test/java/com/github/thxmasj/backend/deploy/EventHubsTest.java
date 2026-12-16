package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.test.Mocks;
import com.pulumi.test.PulumiTest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

public class EventHubsTest {

  private static final String NAMESPACE = "azure-native:eventhub:Namespace";
  private static final String EVENT_HUB = "azure-native:eventhub:EventHub";
  private static final String ID = "/subscriptions/0000/resourceGroups/shop-events1234/providers/Microsoft.EventHub/namespaces/shop-events5678";

  // The resources registered, with their inputs
  private final List<Mocks.ResourceArgs> registered = new CopyOnWriteArrayList<>();

  @AfterAll
  static void cleanup() {
    PulumiTest.cleanup();
  }

  @Test
  void aStandardNamespaceHasTheEventHubs() {
    create(List.of("shop.orders", "payments"), 4);

    assertThat(registered).filteredOn(r -> r.type.equals(NAMESPACE)).singleElement().satisfies(namespace ->
        assertThat(namespace.inputs)
            .containsEntry("resourceGroupName", "shop-events")
            .containsEntry("sku", Map.of("name", "Standard", "tier", "Standard", "capacity", 1.0))
            .containsEntry("minimumTlsVersion", "1.2"));
    assertThat(registered).filteredOn(r -> r.type.equals(EVENT_HUB))
        .extracting(r -> r.inputs.get("eventHubName"))
        .containsExactlyInAnyOrder("shop.orders", "payments");
    assertThat(registered).filteredOn(r -> r.type.equals(EVENT_HUB)).allSatisfy(eventHub ->
        assertThat(eventHub.inputs)
            .containsEntry("namespaceName", "shop-events")
            .containsEntry("partitionCount", 4.0));
  }

  @Test
  void theStandardTierHasUpTo32Partitions() {
    assertThatThrownBy(() -> create(List.of("orders"), 33))
        .hasStackTraceContaining("The Standard tier has 1 to 32 partitions, not 33");
  }

  @Test
  void theNamespaceIsFoundByItsResourceId() {
    assertThat(EventHubs.resourceGroup(ID)).isEqualTo("shop-events1234");
    assertThat(EventHubs.namespaceName(ID)).isEqualTo("shop-events5678");
    assertThat(EventHubs.bootstrapServers("shop-events5678")).isEqualTo("shop-events5678.servicebus.windows.net:9093");
    assertThatThrownBy(() -> EventHubs.namespaceName("/subscriptions/0000/resourceGroups/shop"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theClientsLogInWithTheConnectionStringAsThePassword() {
    assertThat(EventHubs.saslJaasConfig("Endpoint=sb://shop.servicebus.windows.net/;SharedAccessKeyName=shop;SharedAccessKey=k+y="))
        .isEqualTo("org.apache.kafka.common.security.plain.PlainLoginModule required username=\"$ConnectionString\""
            + " password=\"Endpoint=sb://shop.servicebus.windows.net/;SharedAccessKeyName=shop;SharedAccessKey=k+y=\";");
  }

  /// Creates the event hubs of a namespace named shop-events, with mocks giving each resource its name as its name and
  /// `-id` added as its id
  private void create(List<String> eventHubs, int partitionCount) {
    Mocks mocks = args -> {
      registered.add(args);
      var outputs = new HashMap<>(args.inputs);
      outputs.putIfAbsent("name", args.name);
      return CompletableFuture.completedFuture(Mocks.ResourceResult.of(Optional.of(args.name + "-id"), outputs));
    };
    PulumiTest.withMocks(mocks)
        .runTest(_ -> new EventHubs("shop-events", eventHubs, partitionCount, ComponentResourceOptions.Empty))
        .throwOnError();
  }

}
