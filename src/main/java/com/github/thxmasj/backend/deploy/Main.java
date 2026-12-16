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
    var app = new FunctionsApp(
        name,
        new FunctionsAppArgs(
            config.require("image"),
            config.getObject("migrateArgs", TypeShape.list(String.class)).orElse(DEFAULT_MIGRATE_ARGS),
            config.getObject("environment", TypeShape.map(String.class, String.class)).orElse(Map.of()),
            config.getSecretObject("secretEnvironment", TypeShape.map(String.class, String.class))
                .applyValue(e -> e.orElse(Map.of())),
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
            kafka(ctx, config, name),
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

  /// The connection to the namespace of `eventHubs`, which this stack creates, or to the namespace `eventHubsNamespace`
  /// of another stack, or `null` for none
  private static KafkaConnection kafka(Context ctx, Config config, String name) {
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
      return null;
    }
    return new KafkaConnection(
        namespaceId,
        optional(config, "kafkaBootstrapServersEnvironment").orElse(null),
        optional(config, "kafkaSaslJaasConfigEnvironment").orElse(null),
        triggers
    );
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
