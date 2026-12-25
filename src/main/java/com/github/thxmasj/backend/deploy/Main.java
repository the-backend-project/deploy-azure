package com.github.thxmasj.backend.deploy;

import static com.github.thxmasj.backend.deploy.ContainerAppArgs.containerAppArgs;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Alerts.alerts;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Database.database;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Environment.environment;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Functions.functions;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Scale.scale;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.functionsAppArgs;
import static com.github.thxmasj.backend.deploy.SqlDatabaseArgs.sqlDatabaseArgs;

import com.pulumi.Config;
import com.pulumi.Context;
import com.pulumi.Pulumi;
import com.pulumi.core.Output;
import com.pulumi.core.TypeShape;
import com.pulumi.resources.ComponentResourceOptions;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// The Pulumi program deploying an application to Azure Functions, or to Azure Container Apps, configured by the stack
/// configuration described in `Pulumi.yaml`.
///
/// Usage:
///
/// - Run by Pulumi, with no arguments.
/// - `java -jar target/deploy-azure.jar diagram <file> [<stack>]` draws the deployment diagram of the stack selected,
///   or of the one given, as SVG into the file, see [DeploymentDiagram]. Run it in the directory of `Pulumi.yaml`.
public final class Main {

  /// The value of `hosting` which deploys the application to a [FunctionsApp], the default
  static final String FUNCTIONS = "functions";
  /// The value of `hosting` which deploys the application to a [ContainerApp]
  static final String CONTAINER_APPS = "containerApps";

  private Main() {}

  public static void main(String[] args) {
    if (args.length == 0) {
      Pulumi.run(Main::stack);
    } else if (args[0].equals("diagram") && (args.length == 2 || args.length == 3)) {
      var diagram = DeploymentDiagram.of(Main::stack);
      if (args.length == 3)
        diagram.stack(args[2]);
      diagram.draw(Path.of(args[1]));
    } else {
      System.err.println("Usage: deploy-azure [diagram <file> [<stack>]]");
      System.exit(2);
    }
  }

  static void stack(Context ctx) {
    Config config = ctx.config();
    String name = optional(config, "name").orElse(ctx.stackName());
    String hosting = config.get("hosting").orElse(FUNCTIONS);
    if (!hosting.equals(FUNCTIONS) && !hosting.equals(CONTAINER_APPS))
      throw new IllegalArgumentException("hosting must be " + FUNCTIONS + " or " + CONTAINER_APPS + ", not " + hosting);
    if (hosting.equals(CONTAINER_APPS))
      checkContainerApps(config);
    // Checked before any resource is registered or registry asked
    Optional<ContainerAppArgs.RegistryCredentials> registryCredentials = registryCredentials(config);
    if (hosting.equals(FUNCTIONS) && registryCredentials.isPresent())
      throw new IllegalArgumentException("A function app is built from the image on the deploying machine, which pulls"
          + " it with the credentials of docker login, so leave out registryUsername and registryPassword, or set"
          + " hosting to " + CONTAINER_APPS);
    String image = image(ctx, config);
    Kafka kafka = kafka(ctx, config, name);

    var environment = environment().secrets(merge(
        config.getSecretObject("secretEnvironment", TypeShape.map(String.class, String.class))
            .applyValue(e -> e.orElse(Map.of())),
        kafka.environment()
    ));
    config.getObject("environment", TypeShape.map(String.class, String.class)).ifPresent(environment::variables);
    config.getObject("urlEnvironment", TypeShape.list(String.class)).ifPresent(environment::urlVariables);

    var alerts = alerts();
    config.getObject("alertEmails", TypeShape.list(String.class)).ifPresent(alerts::emails);
    config.getInteger("alertFrequency").ifPresent(alerts::frequency);

    if (hosting.equals(CONTAINER_APPS)) {
      var scale = ContainerAppArgs.Scale.scale();
      config.getDouble("cpu").ifPresent(scale::cpu);
      config.getInteger("maximumInstanceCount").ifPresent(scale::maximumReplicaCount);
      var app = new ContainerApp(name, containerAppArgs(image)
          .environment(environment)
          .scale(scale)
          .alerts(alerts)
          .location(optional(config, "containerAppLocation").orElse(null))
          .registryCredentials(registryCredentials.orElse(null))
          .build(), ComponentResourceOptions.Empty);
      ctx.export("url", app.url());
      ctx.export("resourceGroupName", app.resourceGroupName());
      ctx.export("containerAppName", app.containerAppName());
      ctx.export("keyVaultName", app.keyVaultName());
      ctx.export("keyVaultUri", app.keyVaultUri());
      return;
    }

    var args = functionsAppArgs(image).workDirectory(Path.of("target", "azure", ctx.stackName()));
    Optional<Output<String>> virtualNetworkId = virtualNetworkId(ctx, config, name);
    virtualNetworkId.ifPresent(args::virtualNetworkId);
    args.environment(environment);

    if (config.getBoolean("database").orElse(false)) {
      String schema = optional(config, "databaseSchema").orElseThrow(() ->
          new IllegalArgumentException("databaseSchema is required for an application with a database"));
      String role = optional(config, "databaseRole").orElseThrow(() ->
          new IllegalArgumentException("databaseRole is required for an application with a database"));
      var database = database(schema, role, databaseId(ctx, config, name, virtualNetworkId));
      config.getObject("migrateArgs", TypeShape.list(String.class)).ifPresent(database::migrateArgs);
      optional(config, "deployerIp").ifPresent(database::deployerIp);
      optional(config, "provisionImage").ifPresent(database::provisionImage);
      args.database(database);
    }

    var scale = scale();
    config.getInteger("instanceMemory").ifPresent(scale::instanceMemory);
    config.getInteger("maximumInstanceCount").ifPresent(scale::maximumInstanceCount);
    args.scale(scale);

    args.alerts(alerts);

    args.functions(functions().definitions(kafka.functions()).hostExtensions(kafka.hostExtensions()));

    var app = new FunctionsApp(name, args.build(), ComponentResourceOptions.Empty);
    ctx.export("url", app.url());
    ctx.export("resourceGroupName", app.resourceGroupName());
    ctx.export("functionAppName", app.functionAppName());
    app.databaseServer().ifPresent(server -> ctx.export("databaseServer", server));
    app.databaseName().ifPresent(database -> ctx.export("databaseName", database));
    ctx.export("keyVaultName", app.keyVaultName());
    ctx.export("keyVaultUri", app.keyVaultUri());
  }

  /// The image `image`, or else the package `imagePackage` of the release, see [Release]
  private static String image(Context ctx, Config config) {
    Optional<String> imagePackage = optional(config, "imagePackage");
    if (imagePackage.isPresent())
      return Release.of(ctx).image("image", imagePackage.get()).resolve().get("image");
    return optional(config, "image").orElseThrow(() ->
        new IllegalArgumentException("Set image, the image of the application, or imagePackage, its package in a"
            + " release"));
  }

  /// The credentials `registryUsername` and the secret `registryPassword` which a container app pulls its image with,
  /// or none
  private static Optional<ContainerAppArgs.RegistryCredentials> registryCredentials(Config config) {
    Optional<String> username = optional(config, "registryUsername");
    // Pulumi gives the program the value of a secret setting, which getSecret only marks secret
    Optional<Output<String>> password = optional(config, "registryPassword").map(Output::ofSecret);
    if (username.isEmpty() && password.isEmpty())
      return Optional.empty();
    if (username.isEmpty() || password.isEmpty())
      throw new IllegalArgumentException("Set both registryUsername and registryPassword, the credentials of the"
          + " registry of the image, or neither");
    return Optional.of(new ContainerAppArgs.RegistryCredentials(username.get(), password.get()));
  }

  /// Fails for the settings a container app has nothing for: a database, Kafka triggers and a virtual network
  private static void checkContainerApps(Config config) {
    List<String> unsupported = new ArrayList<>();
    if (config.getBoolean("database").orElse(false))
      unsupported.add("database");
    if (!config.getObject("kafkaTriggers", TypeShape.list(Object.class)).orElse(List.of()).isEmpty())
      unsupported.add("kafkaTriggers");
    if (config.getBoolean("virtualNetwork").orElse(false))
      unsupported.add("virtualNetwork");
    if (optional(config, "virtualNetworkId").isPresent())
      unsupported.add("virtualNetworkId");
    if (!unsupported.isEmpty())
      throw new IllegalArgumentException("An application deployed to Container Apps has no database, Kafka triggers"
          + " or virtual network, so leave out " + String.join(", ", unsupported) + ", or set hosting to " + FUNCTIONS);
  }

  /// The database `databaseId` of another stack, or else one which this stack creates, in a server of its own, and
  /// exports as `databaseId`. A server created in a stack with a virtual network gets a private endpoint in it.
  private static Output<String> databaseId(Context ctx, Config config, String name,
      Optional<Output<String>> virtualNetworkId) {
    Optional<String> existing = optional(config, "databaseId");
    if (existing.isPresent())
      return Output.of(existing.get());
    var args = sqlDatabaseArgs();
    virtualNetworkId.ifPresent(args::virtualNetworkId);
    config.get("databaseCollation").ifPresent(args::collation);
    config.getDouble("databaseMinCapacity").ifPresent(args::minCapacity);
    config.getInteger("databaseMaxCapacity").ifPresent(args::maxCapacity);
    config.getInteger("databaseAutoPauseDelay").ifPresent(args::autoPauseDelay);
    config.getBoolean("databaseUseFreeLimit").ifPresent(args::useFreeLimit);
    config.get("databaseFreeLimitExhaustionBehavior").map(Main::freeLimitExhaustionBehavior)
        .ifPresent(args::freeLimitExhaustionBehavior);
    config.getInteger("databaseMaxSize").ifPresent(args::maxSize);
    Output<String> databaseId = new SqlDatabase(name + "-db", args.build(), ComponentResourceOptions.Empty).databaseId();
    ctx.export("databaseId", databaseId);
    return databaseId;
  }

  /// The virtual network `virtualNetworkId` of another stack, or else one which this stack creates, with
  /// `virtualNetwork`, and exports as `virtualNetworkId`, or none
  private static Optional<Output<String>> virtualNetworkId(Context ctx, Config config, String name) {
    Optional<String> existing = optional(config, "virtualNetworkId");
    boolean create = config.getBoolean("virtualNetwork").orElse(false);
    if (existing.isPresent()) {
      if (create)
        throw new IllegalArgumentException(
            "Set either virtualNetwork, to create a virtual network, or virtualNetworkId, not both");
      return Optional.of(Output.of(existing.get()));
    }
    if (!create)
      return Optional.empty();
    Output<String> virtualNetworkId =
        new VirtualNetwork(name + "-network", ComponentResourceOptions.Empty).virtualNetworkId();
    ctx.export("virtualNetworkId", virtualNetworkId);
    return Optional.of(virtualNetworkId);
  }

  private static SqlDatabaseArgs.FreeLimitExhaustionBehavior freeLimitExhaustionBehavior(String value) {
    return switch (value) {
      case "AutoPause" -> SqlDatabaseArgs.FreeLimitExhaustionBehavior.AUTO_PAUSE;
      case "BillOverUsage" -> SqlDatabaseArgs.FreeLimitExhaustionBehavior.BILL_OVER_USAGE;
      default -> throw new IllegalArgumentException(
          "databaseFreeLimitExhaustionBehavior must be AutoPause or BillOverUsage, not " + value);
    };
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

}
