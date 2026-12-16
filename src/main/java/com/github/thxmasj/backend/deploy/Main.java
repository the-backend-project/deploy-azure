package com.github.thxmasj.backend.deploy;

import com.pulumi.Config;
import com.pulumi.Context;
import com.pulumi.Pulumi;
import com.pulumi.core.Output;
import com.pulumi.core.TypeShape;
import com.pulumi.resources.ComponentResourceOptions;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// The Pulumi program deploying an application to Azure Functions, configured by the stack configuration described
/// in `Pulumi.yaml`.
public final class Main {

  /// The arguments which run the migrate admin process of the apps, unless `migrateArgs` says otherwise
  static final List<String> DEFAULT_MIGRATE_ARGS = List.of("migrate");

  private Main() {}

  public static void main(String[] args) {
    Pulumi.run(Main::stack);
  }

  private static void stack(Context ctx) {
    Config config = ctx.config();
    String name = optional(config, "name").orElse(ctx.stackName());
    Kafka kafka = kafka(ctx, config, name);
    var app = new FunctionsApp(
        name,
        new FunctionsAppArgs(
            config.require("image"),
            config.getObject("migrateArgs", TypeShape.list(String.class)).orElse(DEFAULT_MIGRATE_ARGS),
            config.getObject("environment", TypeShape.map(String.class, String.class)).orElse(Map.of()),
            merge(
                config.getSecretObject("secretEnvironment", TypeShape.map(String.class, String.class))
                    .applyValue(e -> e.orElse(Map.of())),
                kafka.environment()
            ),
            config.getObject("urlEnvironment", TypeShape.list(String.class)).orElse(List.of()),
            config.get("databaseRole").orElse("App"),
            optional(config, "databaseSchema").orElse(null),
            config.get("databaseCollation").orElse("Norwegian_100_CS_AS_SC_UTF8"),
            config.getDouble("databaseMinCapacity").orElse(0.5),
            config.getInteger("databaseMaxCapacity").orElse(1),
            config.getInteger("databaseAutoPauseDelay").orElse(60),
            config.getBoolean("databaseUseFreeLimit").orElse(false),
            config.getInteger("instanceMemory").orElse(512),
            config.getInteger("maximumInstanceCount").orElse(10),
            config.getObject("alertEmails", TypeShape.list(String.class)).orElse(List.of()),
            config.getInteger("alertFrequency").orElse(15),
            kafka.functions(),
            kafka.hostExtensions(),
            DatabaseAdministrator.azureCli(),
            optional(config, "deployerIp").orElseGet(Main::publicIp),
            Path.of("target", "azure", ctx.stackName())
        ),
        ComponentResourceOptions.Empty
    );
    ctx.export("url", app.url());
    ctx.export("resourceGroupName", app.resourceGroupName());
    ctx.export("functionAppName", app.functionAppName());
    ctx.export("databaseServer", app.databaseServer());
    ctx.export("databaseName", app.databaseName());
  }

  /// What the application gets from the Event Hubs namespace it has access to: the functions of its Kafka triggers,
  /// the settings of the host they need, and the environment variables of its own Kafka clients and of the triggers
  private record Kafka(
      List<FunctionDefinition> functions,
      Map<String, String> hostExtensions,
      Output<Map<String, String>> environment
  ) {}

  /// Access to the namespace of `eventHubs`, which this stack creates, or to the namespace `eventHubsNamespace` of
  /// another stack, or nothing
  private static Kafka kafka(Context ctx, Config config, String name) {
    List<String> eventHubs = config.getObject("eventHubs", TypeShape.list(String.class)).orElse(List.of());
    Optional<String> existing = optional(config, "eventHubsNamespace");
    List<KafkaTrigger> triggers = config.getObject("kafkaTriggers", TypeShape.<List<Map<String, String>>>builder(List.class)
            .addParameter(TypeShape.map(String.class, String.class))
            .build())
        .orElse(List.of())
        .stream()
        .map(KafkaTrigger::of)
        .toList();
    Output<String> namespaceId;
    if (!eventHubs.isEmpty()) {
      if (existing.isPresent())
        throw new IllegalArgumentException("Set either eventHubs, to create a namespace, or eventHubsNamespace, not both");
      namespaceId = new EventHubs(
          name + "-events",
          eventHubs,
          config.getInteger("eventHubsPartitionCount").orElse(1),
          ComponentResourceOptions.Empty
      ).namespaceId();
      ctx.export("eventHubsNamespace", namespaceId);
    } else if (existing.isPresent()) {
      namespaceId = Output.of(existing.get());
    } else {
      if (!triggers.isEmpty())
        throw new IllegalArgumentException("kafkaTriggers need eventHubs or eventHubsNamespace");
      return new Kafka(List.of(), Map.of(), Output.of(Map.of()));
    }
    var access = new EventHubsAccess(name, namespaceId, ComponentResourceOptions.Empty);
    List<Output<Map<String, String>>> environment = new ArrayList<>();
    optional(config, "kafkaBootstrapServersEnvironment")
        .ifPresent(key -> environment.add(access.bootstrapServers().applyValue(v -> Map.of(key, v))));
    optional(config, "kafkaSaslJaasConfigEnvironment")
        .ifPresent(key -> environment.add(access.saslJaasConfig().applyValue(v -> Map.of(key, v))));
    if (!triggers.isEmpty())
      environment.add(access.triggerEnvironment());
    return new Kafka(
        triggers.stream().map(KafkaTrigger::definition).toList(),
        triggers.isEmpty() ? Map.of() : KafkaTrigger.HOST_EXTENSIONS,
        environment.stream().reduce(Output.of(Map.of()), Main::merge)
    );
  }

  /// The variables of both, which must not have a variable in common
  private static Output<Map<String, String>> merge(Output<Map<String, String>> a, Output<Map<String, String>> b) {
    return Output.tuple(a, b).applyValue(t -> {
      Map<String, String> merged = new LinkedHashMap<>(t.t1);
      t.t2.forEach((key, value) -> {
        if (merged.putIfAbsent(key, value) != null)
          throw new IllegalArgumentException("The environment variable " + key + " is set twice");
      });
      return merged;
    });
  }

  /// A setting which is computed when not set. `Pulumi.yaml` declares it with the default `""`, as a setting without a
  /// default is required.
  private static Optional<String> optional(Config config, String key) {
    return config.get(key).filter(value -> !value.isBlank());
  }

  private static String publicIp() {
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = client.send(
          HttpRequest.newBuilder(URI.create("https://api.ipify.org")).build(),
          HttpResponse.BodyHandlers.ofString()
      );
      if (response.statusCode() != 200)
        throw new IllegalStateException("Failed to look up public IP address: " + response.statusCode());
      return response.body().strip();
    } catch (IOException e) {
      throw new IllegalStateException("Failed to look up public IP address, set deployerIp instead", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

}
