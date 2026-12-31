package com.github.thxmasj.backend.deploy;

import static com.github.thxmasj.backend.deploy.ContainerAppArgs.Scale.scale;
import static com.github.thxmasj.backend.deploy.ContainerAppArgs.containerAppArgs;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Alerts.alerts;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Environment.environment;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pulumi.core.Output;
import com.pulumi.core.internal.Internal;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.test.Mocks;
import com.pulumi.test.PulumiTest;
import com.pulumi.test.TestResult;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

@SuppressWarnings("unchecked")
public class ContainerAppTest {

  private static final String IMAGE = "ghcr.io/example/engine@sha256:0123";
  private static final String ENVIRONMENT = "azure-native:app:ManagedEnvironment";
  private static final String CONTAINER_APP = "azure-native:app:ContainerApp";
  private static final String RULE = "azure-native:monitor:ScheduledQueryRule";
  /// The domain of the ingress the mocks give the container app, and the one which makes its configuration secret, as
  /// azure-native returns it when the container app has secrets
  private static final String DOMAIN = "engine.azurecontainerapps.io";
  private static final String SECRET_CONFIGURATION = "secret";
  /// The types of the resources of a container app which are in a region, an alert rule for each severity
  private static final List<String> REGIONAL = List.of(
      "azure-native:resources:ResourceGroup",
      "azure-native:managedidentity:UserAssignedIdentity",
      "azure-native:keyvault:Vault",
      "azure-native:operationalinsights:Workspace",
      ENVIRONMENT,
      CONTAINER_APP,
      RULE, RULE, RULE);

  // The resources registered, with their inputs
  private final List<Mocks.ResourceArgs> registered = new CopyOnWriteArrayList<>();

  @AfterEach
  void cleanup() {
    PulumiTest.cleanup();
  }

  @Test
  void theEnvironmentHasTheConsumptionProfileAndLogsToTheWorkspace() {
    deploy(containerAppArgs(IMAGE).build());

    assertThat(inputs(ENVIRONMENT))
        .containsEntry("resourceGroupName", "engine")
        .containsEntry("workloadProfiles", List.of(Map.of("name", "Consumption", "workloadProfileType", "Consumption",
            "enableFips", false)))
        .containsEntry("appLogsConfiguration", Map.of(
            "destination", "log-analytics",
            "logAnalyticsConfiguration", Map.of("customerId", "engine-customer", "sharedKey", "key")));
  }

  @Test
  void theContainerAppRunsTheImageOnTheConsumptionProfileWithExternalIngressToPort() {
    deploy(containerAppArgs(IMAGE).build());

    Map<String, Object> app = inputs(CONTAINER_APP);
    assertThat(app)
        .containsEntry("containerAppName", "engine")
        .containsEntry("managedEnvironmentId", "engine-env-id")
        .containsEntry("workloadProfileName", "Consumption")
        .containsEntry("identity", Map.of("type", "UserAssigned", "userAssignedIdentities", List.of("engine-identity-id")));
    assertThat(app.get("configuration")).asInstanceOf(InstanceOfAssertFactories.MAP)
        .containsEntry("activeRevisionsMode", "Single")
        .containsEntry("ingress", Map.of("external", true, "targetPort", 8080.0, "allowInsecure", false,
            "transport", "auto"))
        .doesNotContainKey("registries");
    assertThat(container(app))
        .containsEntry("name", "engine")
        .containsEntry("image", IMAGE)
        .containsEntry("resources", Map.of("cpu", 0.5, "memory", "1Gi"))
        .containsEntry("env", List.of(Map.of("name", "PORT", "value", "8080")));
  }

  @Test
  void theContainerAppScalesFromZeroByConcurrentRequests() {
    deploy(containerAppArgs(IMAGE).scale(scale().cpu(2).maximumReplicaCount(3)).build());

    Map<String, Object> app = inputs(CONTAINER_APP);
    assertThat(container(app)).containsEntry("resources", Map.of("cpu", 2.0, "memory", "4Gi"));
    assertThat(template(app).get("scale")).isEqualTo(Map.of(
        "minReplicas", 0.0,
        "maxReplicas", 3.0,
        "rules", List.of(Map.of("name", "http", "http", Map.of("metadata", Map.of("concurrentRequests", "10"))))));
  }

  @Test
  void theEnvironmentVariablesAreSetAndTheSecretsReferToTheVault() {
    deploy(containerAppArgs(IMAGE)
        .environment(environment()
            .variables(Map.of("DEPTH", "20"))
            .urlVariables(List.of("ISSUER"))
            .secrets(Output.of(Map.of("API_KEY", "secret"))))
        .build());

    Map<String, Object> app = inputs(CONTAINER_APP);
    assertThat(container(app).get("env")).isEqualTo(List.of(
        Map.of("name", "PORT", "value", "8080"),
        Map.of("name", "DEPTH", "value", "20"),
        Map.of("name", "ISSUER", "value", "https://engine.engine.azurecontainerapps.io"),
        Map.of("name", "API_KEY", "secretRef", "api-key")));
    assertThat(app.get("configuration")).asInstanceOf(InstanceOfAssertFactories.MAP)
        .containsEntry("secrets", List.of(Map.of(
            "name", "api-key",
            "keyVaultUrl", "https://engine.vault.azure.net/secrets/API-KEY/1",
            "identity", "engine-identity-id")));
  }

  @Test
  void theImageIsPulledWithTheRegistryCredentialsKeptAsASecret() {
    deploy(containerAppArgs("example.azurecr.io/engine@sha256:0123")
        .environment(environment().secrets(Output.of(Map.of("REGISTRY_PASSWORD", "other"))))
        .registryCredentials(new ContainerAppArgs.RegistryCredentials("puller", Output.ofSecret("password")))
        .build());

    Map<String, Object> configuration = (Map<String, Object>) inputs(CONTAINER_APP).get("configuration");
    assertThat(configuration.get("registries")).isEqualTo(List.of(Map.of(
        "server", "example.azurecr.io",
        "username", "puller",
        "passwordSecretRef", "registry.password")));
    assertThat(configuration.get("secrets")).asInstanceOf(InstanceOfAssertFactories.LIST)
        .contains(Map.of("name", "registry.password", "value", "password"))
        .contains(Map.of("name", "registry-password",
            "keyVaultUrl", "https://engine.vault.azure.net/secrets/REGISTRY-PASSWORD/1",
            "identity", "engine-identity-id"));
  }

  @Test
  void anImageOfDockerHubIsPulledFromDockerIo() {
    deploy(containerAppArgs("example/engine@sha256:0123")
        .registryCredentials(new ContainerAppArgs.RegistryCredentials("puller", Output.ofSecret("password")))
        .build());

    Map<String, Object> configuration = (Map<String, Object>) inputs(CONTAINER_APP).get("configuration");
    assertThat((List<Map<String, Object>>) configuration.get("registries"))
        .extracting(r -> r.get("server")).containsExactly("docker.io");
  }

  @Test
  void theUrlIsThatOfTheIngress() {
    AtomicReference<Output<String>> url = new AtomicReference<>();
    TestResult result = PulumiTest.withMocks(new ContainerAppMocks(registered))
        .runTest(_ -> url.set(new ContainerApp("engine", containerAppArgs(IMAGE).build(),
            ComponentResourceOptions.Empty).url()))
        .throwOnError();
    assertThat(result.exceptions()).isEmpty();
    assertThat(PulumiTest.extractValue(url.get())).isEqualTo("https://engine.engine.azurecontainerapps.io/");
  }

  @Test
  void theUrlIsNotSecretThoughTheConfigurationIs() {
    AtomicReference<Output<String>> url = new AtomicReference<>();
    PulumiTest.withMocks(new ContainerAppMocks(registered, SECRET_CONFIGURATION))
        .runTest(_ -> url.set(new ContainerApp("engine", containerAppArgs(IMAGE)
            .environment(environment().secrets(Output.of(Map.of("API_KEY", "secret"))))
            .build(), ComponentResourceOptions.Empty).url()))
        .throwOnError();
    assertThat(PulumiTest.extractValue(url.get())).isEqualTo("https://engine.engine.azurecontainerapps.io/");
    assertThat(Internal.of(url.get()).isSecret().join()).isFalse();
  }

  @Test
  void theConfigurationOfTheMocksIsSecret() {
    AtomicReference<Output<?>> configuration = new AtomicReference<>();
    PulumiTest.withMocks(new ContainerAppMocks(registered, SECRET_CONFIGURATION))
        .runTest(_ -> configuration.set(new com.pulumi.azurenative.app.ContainerApp("engine",
            com.pulumi.azurenative.app.ContainerAppArgs.builder().resourceGroupName("engine").build()).configuration()))
        .throwOnError();
    assertThat(Internal.of(configuration.get()).isSecret().join()).isTrue();
  }

  @Test
  void anIngressWithAnotherHostNameFailsTheUpdate() {
    assertThatThrownBy(() -> PulumiTest.withMocks(new ContainerAppMocks(registered, "elsewhere.azurecontainerapps.io"))
        .runTest(_ -> new ContainerApp("engine", containerAppArgs(IMAGE).build(), ComponentResourceOptions.Empty))
        .throwOnError())
        .hasStackTraceContaining("The host name of the container app is engine.elsewhere.azurecontainerapps.io, not"
            + " engine.engine.azurecontainerapps.io");
  }

  @Test
  void theAlertsAreOnTheConsoleLogsOfTheWorkspace() {
    deploy(containerAppArgs(IMAGE).alerts(alerts().frequency(5)).build());

    assertThat(registered).filteredOn(r -> r.type.equals(RULE)).hasSize(3).allSatisfy(rule -> {
      assertThat(rule.inputs).containsEntry("scopes", List.of("engine-workspace-id"));
      assertThat(rule.inputs.toString()).contains("ContainerAppConsoleLogs_CL");
    });
  }

  @Test
  void everyResourceIsInTheRegionGiven() {
    deploy(containerAppArgs(IMAGE)
        .location("uksouth")
        .environment(environment().secrets(Output.of(Map.of("API_KEY", "secret"))))
        .alerts(alerts().emails(List.of("ops@example.com")))
        .build());

    assertThat(regional()).extracting(r -> r.type).containsExactlyInAnyOrder(REGIONAL.toArray(String[]::new));
    assertThat(regional()).allSatisfy(r -> assertThat(r.inputs).as(r.type).containsEntry("location", "uksouth"));
    // Action groups are global
    assertThat(inputs("azure-native:monitor:ActionGroup")).containsEntry("location", "Global");
  }

  @Test
  void everyResourceIsInTheRegionOfTheStackByDefault() {
    deploy(containerAppArgs(IMAGE).build());

    assertThat(regional()).extracting(r -> r.type).containsExactlyInAnyOrder(REGIONAL.toArray(String[]::new));
    assertThat(regional()).allSatisfy(r -> assertThat(r.inputs).as(r.type).doesNotContainKey("location"));
  }

  @Test
  void anEnvironmentVariableIsSetOnce() {
    assertThatThrownBy(() -> deploy(containerAppArgs(IMAGE)
        .environment(environment().variables(Map.of("PORT", "80")))
        .build()))
        .hasMessageContaining("PORT is set twice");
  }

  @Test
  void theNameIsThatOfAContainerApp() {
    assertThatThrownBy(() -> deploy("engine-", containerAppArgs(IMAGE).build())).hasMessageContaining("at most 32");
    PulumiTest.cleanup();
    assertThatThrownBy(() -> deploy("a".repeat(33), containerAppArgs(IMAGE).build()))
        .hasMessageContaining("at most 32");
    PulumiTest.cleanup();
    assertThatThrownBy(() -> deploy("chess--engine", containerAppArgs(IMAGE).build()))
        .hasMessageContaining("without --");
  }

  @Test
  void theSecretOfAVariableIsNamedInLowerCase() {
    assertThat(ContainerApp.secretName("KAFKA_SASL_JAAS_CONFIG")).isEqualTo("kafka-sasl-jaas-config");
  }

  private void deploy(ContainerAppArgs args) {
    deploy("engine", args);
  }

  private void deploy(String name, ContainerAppArgs args) {
    PulumiTest.withMocks(new ContainerAppMocks(registered))
        .runTest(_ -> new ContainerApp(name, args, ComponentResourceOptions.Empty))
        .throwOnError();
  }

  /// The resources of a container app which are in a region, one of each type but the alert rules, one of each severity
  private List<Mocks.ResourceArgs> regional() {
    return registered.stream().filter(r -> REGIONAL.contains(r.type)).toList();
  }

  private Map<String, Object> inputs(String type) {
    return registered.stream().filter(r -> r.type.equals(type)).findFirst().orElseThrow().inputs;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> template(Map<String, Object> app) {
    return (Map<String, Object>) app.get("template");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> container(Map<String, Object> app) {
    return ((List<Map<String, Object>>) template(app).get("containers")).getFirst();
  }

  /// Mocks giving each resource its name and a suffix as its id, the outputs the component reads, and the host name of
  /// the container app in the domain given, by default that of its environment, with the configuration secret for
  /// [#SECRET_CONFIGURATION]
  private record ContainerAppMocks(List<Mocks.ResourceArgs> registered, String domain) implements Mocks {

    /// The marker of a secret value in the outputs of a resource, as Pulumi serializes them
    private static final String SIGNATURE = "4dabf18193072939515e22adb298388d";
    private static final String SECRET = "1b47061264138c4ac30d75fd1eb44270";

    ContainerAppMocks(List<Mocks.ResourceArgs> registered) {
      this(registered, DOMAIN);
    }

    @Override
    public CompletableFuture<ResourceResult> newResourceAsync(ResourceArgs args) {
      registered.add(args);
      Map<String, Object> outputs = new HashMap<>(args.inputs);
      outputs.remove("identity");
      outputs.putIfAbsent("name", args.name);
      String suffix = switch (args.type) {
        case "azure-native:managedidentity:UserAssignedIdentity" -> {
          outputs.put("principalId", args.name + "-principal");
          outputs.put("clientId", args.name + "-client");
          yield "-identity-id";
        }
        case "azure-native:operationalinsights:Workspace" -> {
          outputs.put("customerId", args.name + "-customer");
          yield "-workspace-id";
        }
        case ENVIRONMENT -> {
          outputs.put("defaultDomain", args.name + ".azurecontainerapps.io");
          yield "-env-id";
        }
        case CONTAINER_APP -> {
          @SuppressWarnings("unchecked")
          Map<String, Object> configuration = new HashMap<>((Map<String, Object>)
              args.inputs.getOrDefault("configuration", Map.of()));
          boolean secret = domain.equals(SECRET_CONFIGURATION);
          configuration.put("ingress", Map.of("fqdn", args.name + "." + (secret ? DOMAIN : domain)));
          outputs.put("configuration", secret ? Map.of(SIGNATURE, SECRET, "value", configuration) : configuration);
          yield "-app-id";
        }
        case "azure-native:keyvault:Vault" -> {
          outputs.put("properties", Map.of("tenantId", "0", "sku", Map.of("family", "A", "name", "standard"),
              "vaultUri", "https://" + args.name + ".vault.azure.net/"));
          yield "-vault-id";
        }
        case "azure-native:keyvault:Secret" -> {
          outputs.put("properties", Map.of("secretUriWithVersion",
              "https://engine.vault.azure.net/secrets/" + args.inputs.get("secretName") + "/1"));
          yield "-secret-id";
        }
        default -> "-id";
      };
      return CompletableFuture.completedFuture(ResourceResult.of(Optional.of(args.name + suffix), outputs));
    }

    @Override
    public CompletableFuture<Map<String, Object>> callAsync(CallArgs args) {
      return CompletableFuture.completedFuture(Map.of("tenantId", "0", "subscriptionId", "0", "objectId", "0",
          "clientId", "0", "primarySharedKey", "key"));
    }

  }

}
