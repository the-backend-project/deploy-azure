package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.test.Mocks;
import com.pulumi.test.PulumiTest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

public class EventHubsAccessTest {

  private static final String RULE = "azure-native:eventhub:NamespaceAuthorizationRule";
  private static final String ID =
      "/subscriptions/0000/resourceGroups/shop-events1234/providers/Microsoft.EventHub/namespaces/shop-events5678";
  private static final String CONNECTION_STRING =
      "Endpoint=sb://shop-events5678.servicebus.windows.net/;SharedAccessKeyName=api;SharedAccessKey=k+y=";

  // The resources registered and the functions called, with their inputs
  private final List<Mocks.ResourceArgs> registered = new CopyOnWriteArrayList<>();
  private final List<Mocks.CallArgs> called = new CopyOnWriteArrayList<>();

  @AfterAll
  static void cleanup() {
    PulumiTest.cleanup();
  }

  @Test
  void theApplicationHasARuleOfItsOwnOnTheNamespace() {
    access(_ -> {});

    assertThat(registered).filteredOn(r -> r.type.equals(RULE)).singleElement().satisfies(rule ->
        assertThat(rule.inputs)
            .containsEntry("resourceGroupName", "shop-events1234")
            .containsEntry("namespaceName", "shop-events5678")
            .containsEntry("authorizationRuleName", "api")
            .containsEntry("rights", List.of("Send", "Listen")));
    assertThat(called).singleElement().satisfies(call -> {
      assertThat(call.token).isEqualTo("azure-native:eventhub:listNamespaceKeys");
      assertThat(call.args)
          .containsEntry("resourceGroupName", "shop-events1234")
          .containsEntry("namespaceName", "shop-events5678")
          .containsEntry("authorizationRuleName", "api");
    });
  }

  @Test
  void theClientsLogInWithTheConnectionStringAsThePassword() {
    var settings = new AtomicReference<List<String>>();
    access(a -> Output.tuple(a.bootstrapServers(), a.saslJaasConfig()).applyValue(t -> {
      settings.set(List.of(t.t1, t.t2));
      return null;
    }));

    assertThat(settings.get()).containsExactly(
        "shop-events5678.servicebus.windows.net:9093",
        "org.apache.kafka.common.security.plain.PlainLoginModule required username=\"$ConnectionString\" password=\""
            + CONNECTION_STRING + "\";"
    );
  }

  @Test
  void theTriggersGetTheBrokersAndTheConnectionString() {
    var environment = new AtomicReference<Map<String, String>>();
    access(a -> a.triggerEnvironment().applyValue(e -> {
      environment.set(e);
      return null;
    }));

    assertThat(environment.get()).isEqualTo(Map.of(
        "EVENTHUBS_KAFKA_BROKERS", "shop-events5678.servicebus.windows.net:9093",
        "EVENTHUBS_CONNECTION_STRING", CONNECTION_STRING
    ));
  }

  @Test
  void quotesInTheConnectionStringAreEscaped() {
    assertThat(EventHubsAccess.saslJaasConfig("a\"b\\c")).endsWith("password=\"a\\\"b\\\\c\";");
  }

  @Test
  void anIdWhichIsntOfANamespaceIsRefused() {
    assertThatThrownBy(() -> EventHubsAccess.namespaceName("/subscriptions/0000/resourceGroups/shop"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /// Gives an application named api access to a namespace, with mocks answering the keys of every rule with the
  /// connection string
  private void access(Consumer<EventHubsAccess> use) {
    Mocks mocks = new Mocks() {
      @Override
      public CompletableFuture<ResourceResult> newResourceAsync(ResourceArgs args) {
        registered.add(args);
        var outputs = new HashMap<>(args.inputs);
        outputs.putIfAbsent("name", args.name);
        return CompletableFuture.completedFuture(ResourceResult.of(Optional.of(args.name + "-id"), outputs));
      }

      @Override
      public CompletableFuture<Map<String, Object>> callAsync(CallArgs args) {
        called.add(args);
        return CompletableFuture.completedFuture(Map.of("primaryConnectionString", CONNECTION_STRING));
      }
    };
    PulumiTest.withMocks(mocks)
        .runTest(_ -> use.accept(new EventHubsAccess("api", Output.of(ID), ComponentResourceOptions.Empty)))
        .throwOnError();
  }

}
