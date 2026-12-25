package com.github.thxmasj.backend.deploy;

import com.pulumi.azurenative.app.ContainerAppArgs.Builder;
import com.pulumi.azurenative.app.ManagedEnvironment;
import com.pulumi.azurenative.app.ManagedEnvironmentArgs;
import com.pulumi.azurenative.app.enums.ActiveRevisionsMode;
import com.pulumi.azurenative.app.enums.ManagedServiceIdentityType;
import com.pulumi.azurenative.app.inputs.AppLogsConfigurationArgs;
import com.pulumi.azurenative.app.inputs.ConfigurationArgs;
import com.pulumi.azurenative.app.inputs.ContainerArgs;
import com.pulumi.azurenative.app.inputs.ContainerResourcesArgs;
import com.pulumi.azurenative.app.inputs.EnvironmentVarArgs;
import com.pulumi.azurenative.app.inputs.HttpScaleRuleArgs;
import com.pulumi.azurenative.app.inputs.IngressArgs;
import com.pulumi.azurenative.app.inputs.LogAnalyticsConfigurationArgs;
import com.pulumi.azurenative.app.inputs.ManagedServiceIdentityArgs;
import com.pulumi.azurenative.app.inputs.RegistryCredentialsArgs;
import com.pulumi.azurenative.app.inputs.ScaleArgs;
import com.pulumi.azurenative.app.inputs.ScaleRuleArgs;
import com.pulumi.azurenative.app.inputs.SecretArgs;
import com.pulumi.azurenative.app.inputs.TemplateArgs;
import com.pulumi.azurenative.app.inputs.WorkloadProfileArgs;
import com.pulumi.azurenative.app.outputs.ConfigurationResponse;
import com.pulumi.azurenative.app.outputs.IngressResponse;
import com.pulumi.azurenative.managedidentity.UserAssignedIdentity;
import com.pulumi.azurenative.managedidentity.UserAssignedIdentityArgs;
import com.pulumi.azurenative.operationalinsights.OperationalinsightsFunctions;
import com.pulumi.azurenative.operationalinsights.Workspace;
import com.pulumi.azurenative.operationalinsights.WorkspaceArgs;
import com.pulumi.azurenative.operationalinsights.enums.WorkspaceSkuNameEnum;
import com.pulumi.azurenative.operationalinsights.inputs.GetSharedKeysArgs;
import com.pulumi.azurenative.operationalinsights.inputs.WorkspaceSkuArgs;
import com.pulumi.azurenative.resources.ResourceGroup;
import com.pulumi.azurenative.resources.ResourceGroupArgs;
import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
import com.pulumi.resources.Resource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/// An application deployed to [Azure Container Apps](https://learn.microsoft.com/azure/container-apps/), on the
/// Consumption workload profile, as an alternative to a [FunctionsApp] on Flex Consumption, for an application without a
/// database. The container app runs the image as it is, in a container, pulled from its registry by its digest, see
/// [ContainerAppArgs#image()], with the credentials of [ContainerAppArgs#registryCredentials()] if they are given, rather
/// than a package built from its file system: processes the application starts get the image's own C library, and a replica may have up to 4 vCPUs. It scales to zero, as a function app does.
///
/// It is created with:
///
/// - a Container Apps environment of its own, with workload profiles, of which it has only the Consumption profile,
///   which has no base fee, and which writes what the container app writes to stdout to a Log Analytics workspace,
/// - a user-assigned managed identity, which reads the secret environment variables of the application, see
///   [FunctionsAppArgs.Environment#secrets()], from a Key Vault of its own, see [SecretVault], and which the
///   application gets the tokens of from `IDENTITY_ENDPOINT` and `IDENTITY_HEADER`, as in Azure Functions,
/// - external HTTPS ingress to the port in `PORT`, and a rule scaling it by the number of concurrent requests, from no
///   replicas to the maximum, see [ContainerAppArgs.Scale],
/// - the alerts on the events the application writes for monitoring, on the console logs of the workspace, see
///   [EventAlert.Logs#CONTAINER_APPS].
///
/// All of them are in a resource group of its own, and in the region of [ContainerAppArgs#location()], which is that of
/// the stack, `azure-native:location`, unless it is given.
///
/// The ingress of Container Apps ends a request after 240 seconds, as the front end of a function app does after 230.
public class ContainerApp extends ComponentResource {

  /// The port the application serves HTTP on, which it is given in `PORT`
  static final int PORT = 8080;
  /// The name of the Consumption workload profile of the environment
  static final String CONSUMPTION = "Consumption";
  /// Concurrent requests to a replica before another one is started, the default of Container Apps
  static final int CONCURRENT_REQUESTS = 10;
  /// The name of the secret of the container app which keeps the password of the registry: with a dot, which the name
  /// of the secret of an environment variable never has, see [#secretName(String)]
  static final String REGISTRY_PASSWORD = "registry.password";

  private final Output<String> url;
  private final Output<String> resourceGroupName;
  private final Output<String> containerAppName;
  private final Output<String> keyVaultName;
  private final Output<String> keyVaultUri;
  private final Output<DiagramModel.App> diagram;

  /// @param name the name of the application, which its resources are named after, and its container app is named:
  ///     lower case letters, digits and hyphens, starting with a letter and ending with a letter or a digit, without
  ///     `--`, at most 32
  public ContainerApp(String name, ContainerAppArgs args, ComponentResourceOptions options) {
    super("tits:azure:ContainerApp", name, options);
    if (!name.matches("[a-z]([a-z0-9-]{0,30}[a-z0-9])?") || name.contains("--"))
      throw new IllegalArgumentException("Name must be lower case letters, digits and hyphens, starting with a letter"
          + " and ending with a letter or a digit, without --, at most 32, but is " + name);
    FunctionsAppArgs.Environment environmentArgs = args.environment();
    // The diagram shows the image by its name only, and doesn't need Docker
    String image = DiagramModel.drawing ? args.image() : ContainerImage.pin(args.image());

    // A resource takes the region of the provider, not that of its resource group, so each one is given the region,
    // or none for that of the provider
    Output<String> location = args.location() == null ? null : Output.of(args.location());
    var group = new ResourceGroup(name, ResourceGroupArgs.builder().location(location).build(), child());
    var identity = new UserAssignedIdentity(name, UserAssignedIdentityArgs.builder()
        .resourceGroupName(group.name())
        .location(location)
        .build(), child());
    var vault = new SecretVault(name, group.name(), location, identity.principalId(), environmentArgs.secrets(), this);

    var workspace = new Workspace(name, WorkspaceArgs.builder()
        .resourceGroupName(group.name())
        .location(location)
        .sku(WorkspaceSkuArgs.builder().name(WorkspaceSkuNameEnum.PerGB2018).build())
        .retentionInDays(30)
        .build(), child());
    Output<String> sharedKey = OperationalinsightsFunctions.getSharedKeys(GetSharedKeysArgs.builder()
            .resourceGroupName(group.name())
            .workspaceName(workspace.name())
            .build())
        .applyValue(keys -> keys.primarySharedKey().orElseThrow())
        .asSecret();
    var environment = new ManagedEnvironment(name, ManagedEnvironmentArgs.builder()
        .resourceGroupName(group.name())
        .location(location)
        .workloadProfiles(WorkloadProfileArgs.builder().name(CONSUMPTION).workloadProfileType(CONSUMPTION).build())
        .appLogsConfiguration(AppLogsConfigurationArgs.builder()
            .destination("log-analytics")
            .logAnalyticsConfiguration(LogAnalyticsConfigurationArgs.builder()
                .customerId(workspace.customerId())
                .sharedKey(sharedKey)
                .build())
            .build())
        .build(), child());
    if (args.alerts().frequency() > 0)
      EventAlert.createAll(name, group.name(), workspace.id(), EventAlert.Logs.CONTAINER_APPS, args.location(),
          args.alerts().emails(), args.alerts().frequency(), child());

    // The container app is named by the program, in an environment of its own, so that its URL is known before it is
    // created and can be given to the application
    Output<String> hostName = Output.format("%s.%s", name, environment.defaultDomain());
    Output<String> appUrl = Output.format("https://%s", hostName);
    Map<String, Output<String>> appEnvironment = new LinkedHashMap<>();
    appEnvironment.put("PORT", Output.of(String.valueOf(PORT)));
    environmentArgs.variables().forEach((key, value) -> put(appEnvironment, key, Output.of(value)));
    environmentArgs.outputs().forEach((key, value) -> put(appEnvironment, key, value));
    environmentArgs.urlVariables().forEach(key -> put(appEnvironment, key, appUrl));
    List<Output<EnvironmentVarArgs>> variables = new ArrayList<>();
    appEnvironment.forEach((key, value) ->
        variables.add(value.applyValue(v -> EnvironmentVarArgs.builder().name(key).value(v).build())));

    // The secrets are kept in the vault, and the secrets of the container app refer to them, which the environment
    // variables refer to in turn
    ContainerAppArgs.RegistryCredentials registryCredentials = args.registryCredentials();
    Output<Secrets> secrets = Output.tuple(vault.secretUris(), identity.id()).applyValue(t -> {
      Map<String, String> variablesByName = new HashMap<>();
      List<SecretArgs> secretArgs = new ArrayList<>();
      // The password is given as the output it is, rather than resolved here, so that only it is secret, and the
      // configuration and the template of the container app, which the secrets go into, still show in a preview
      if (registryCredentials != null)
        secretArgs.add(SecretArgs.builder().name(REGISTRY_PASSWORD).value(registryCredentials.password()).build());
      List<EnvironmentVarArgs> secretVariables = new ArrayList<>();
      t.t1.forEach((variable, uri) -> {
        if (appEnvironment.containsKey(variable))
          throw new IllegalArgumentException("The environment variable " + variable + " is set twice");
        String secretName = secretName(variable);
        String other = variablesByName.put(secretName, variable);
        if (other != null)
          throw new IllegalArgumentException("The secret environment variables " + other + " and " + variable
              + " have the same name as secrets of the container app, " + secretName);
        secretArgs.add(SecretArgs.builder().name(secretName).keyVaultUrl(uri).identity(t.t2).build());
        secretVariables.add(EnvironmentVarArgs.builder().name(variable).secretRef(secretName).build());
      });
      return new Secrets(secretArgs, secretVariables);
    });

    Builder appArgs = com.pulumi.azurenative.app.ContainerAppArgs.builder()
        .containerAppName(name)
        .resourceGroupName(group.name())
        .location(location)
        .managedEnvironmentId(environment.id())
        .workloadProfileName(CONSUMPTION)
        .identity(ManagedServiceIdentityArgs.builder()
            .type(ManagedServiceIdentityType.UserAssigned)
            .userAssignedIdentities(identity.id().applyValue(List::of))
            .build())
        .configuration(secrets.applyValue(s -> {
          var configuration = ConfigurationArgs.builder()
              .activeRevisionsMode(ActiveRevisionsMode.Single)
              .ingress(IngressArgs.builder()
                  .external(true)
                  .targetPort(PORT)
                  .allowInsecure(false)
                  .build())
              .secrets(s.secrets());
          if (registryCredentials != null)
            configuration.registries(RegistryCredentialsArgs.builder()
                .server(ContainerImage.registry(image))
                .username(registryCredentials.username())
                .passwordSecretRef(REGISTRY_PASSWORD)
                .build());
          return configuration.build();
        }))
        .template(Output.tuple(Output.all(variables), secrets).applyValue(t -> TemplateArgs.builder()
            .containers(ContainerArgs.builder()
                .name(name)
                .image(image)
                .env(concat(t.t1, t.t2.variables()))
                .resources(ContainerResourcesArgs.builder()
                    .cpu(args.scale().cpu())
                    .memory(args.scale().memory())
                    .build())
                .build())
            .scale(ScaleArgs.builder()
                .minReplicas(0)
                .maxReplicas(args.scale().maximumReplicaCount())
                .rules(ScaleRuleArgs.builder()
                    .name("http")
                    .http(HttpScaleRuleArgs.builder()
                        .metadata(Map.of("concurrentRequests", String.valueOf(CONCURRENT_REQUESTS)))
                        .build())
                    .build())
                .build())
            .build()));
    // The identity must have access to the secrets before the container app resolves them
    var app = new com.pulumi.azurenative.app.ContainerApp(name, appArgs.build(), child(vault.access()));

    // The host name of the ingress is checked against the one given to the application. The configuration it is read
    // from is secret, as it holds the secrets of the container app, so the check is an output of the component of its
    // own, which fails the update, and the URL, which isn't secret, waits on the container app but not on the check
    Output<String> ingressHostName = Output.tuple(app.configuration(), hostName).applyValue(t -> {
      String fqdn = t.t1.flatMap(ConfigurationResponse::ingress).map(IngressResponse::fqdn).orElseThrow(() ->
          new IllegalStateException("The container app has no ingress"));
      if (!fqdn.equals(t.t2))
        throw new IllegalStateException("The host name of the container app is " + fqdn + ", not " + t.t2
            + " as given to the application");
      return fqdn;
    });
    this.url = Output.tuple(app.id(), hostName).applyValue(t -> "https://" + t.t2 + "/");
    this.resourceGroupName = group.name();
    this.containerAppName = app.name();
    this.keyVaultName = vault.name();
    this.keyVaultUri = vault.uri();
    this.diagram = Output.tuple(group.name(), vault.name(), hostName, FunctionsApp.environment(appEnvironment))
        .applyValue(t -> new DiagramModel.App(name, true, args.image(), t.t1, t.t2, t.t3, t.t4, Optional.empty(),
            Optional.empty(), Optional.empty()));
    Map<String, Output<?>> outputs = new LinkedHashMap<>();
    outputs.put("url", url);
    outputs.put("ingressHostName", ingressHostName);
    outputs.put("resourceGroupName", resourceGroupName);
    outputs.put("containerAppName", containerAppName);
    outputs.put("keyVaultName", keyVaultName);
    outputs.put("keyVaultUri", keyVaultUri);
    registerOutputs(outputs);
  }

  /// The URL of the container app, `https://`, its host name and `/`, as [FunctionsApp#url()] is. It isn't secret,
  /// though the configuration of the container app, which its ingress's host name is checked against, is when it has
  /// secrets.
  public Output<String> url() {
    return url;
  }

  public Output<String> resourceGroupName() {
    return resourceGroupName;
  }

  public Output<String> containerAppName() {
    return containerAppName;
  }

  /// The name of the Key Vault which keeps the secret environment variables of the application
  public Output<String> keyVaultName() {
    return keyVaultName;
  }

  /// The URI of the Key Vault which keeps the secret environment variables of the application
  public Output<String> keyVaultUri() {
    return keyVaultUri;
  }

  /// What [DeploymentDiagram] draws of it
  Output<DiagramModel.App> diagram() {
    return diagram;
  }

  /// The secrets of the container app, and the environment variables which refer to them
  private record Secrets(List<SecretArgs> secrets, List<EnvironmentVarArgs> variables) {}

  /// The name of the secret of the container app of an environment variable, which may only have lower case letters,
  /// digits and hyphens: the name of its secret in Key Vault, see [SecretVault#secretName(String)], in lower case
  static String secretName(String variable) {
    return SecretVault.secretName(variable).toLowerCase(Locale.ROOT);
  }

  private static void put(Map<String, Output<String>> environment, String key, Output<String> value) {
    if (environment.putIfAbsent(key, value) != null)
      throw new IllegalArgumentException("The environment variable " + key + " is set twice");
  }

  private static <T> List<T> concat(List<T> a, List<T> b) {
    List<T> list = new ArrayList<>(a);
    list.addAll(b);
    return list;
  }

  private CustomResourceOptions child(Resource... dependencies) {
    return CustomResourceOptions.builder().parent(this).dependsOn(dependencies).build();
  }

}
