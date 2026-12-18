package com.github.thxmasj.backend.deploy;

import static java.util.stream.Collectors.joining;

import com.pulumi.azurenative.applicationinsights.Component;
import com.pulumi.azurenative.applicationinsights.ComponentArgs;
import com.pulumi.azurenative.applicationinsights.enums.ApplicationType;
import com.pulumi.azurenative.authorization.AuthorizationFunctions;
import com.pulumi.azurenative.authorization.RoleAssignment;
import com.pulumi.azurenative.authorization.RoleAssignmentArgs;
import com.pulumi.azurenative.authorization.enums.PrincipalType;
import com.pulumi.azurenative.containerinstance.ContainerGroup;
import com.pulumi.azurenative.containerinstance.ContainerGroupArgs;
import com.pulumi.azurenative.containerinstance.enums.ContainerGroupRestartPolicy;
import com.pulumi.azurenative.containerinstance.enums.OperatingSystemTypes;
import com.pulumi.azurenative.containerinstance.enums.ResourceIdentityType;
import com.pulumi.azurenative.containerinstance.inputs.ContainerArgs;
import com.pulumi.azurenative.containerinstance.inputs.ContainerGroupIdentityArgs;
import com.pulumi.azurenative.containerinstance.inputs.EnvironmentVariableArgs;
import com.pulumi.azurenative.containerinstance.inputs.ImageRegistryCredentialArgs;
import com.pulumi.azurenative.containerinstance.inputs.ResourceRequestsArgs;
import com.pulumi.azurenative.containerinstance.inputs.ResourceRequirementsArgs;
import com.pulumi.azurenative.containerregistry.ContainerregistryFunctions;
import com.pulumi.azurenative.containerregistry.inputs.GetRegistryArgs;
import com.pulumi.azurenative.containerregistry.outputs.GetRegistryResult;
import com.pulumi.azurenative.managedidentity.UserAssignedIdentity;
import com.pulumi.azurenative.managedidentity.UserAssignedIdentityArgs;
import com.pulumi.azurenative.operationalinsights.Workspace;
import com.pulumi.azurenative.operationalinsights.WorkspaceArgs;
import com.pulumi.azurenative.operationalinsights.enums.WorkspaceSkuNameEnum;
import com.pulumi.azurenative.operationalinsights.inputs.WorkspaceSkuArgs;
import com.pulumi.azurenative.resources.ResourceGroup;
import com.pulumi.azurenative.resources.ResourceGroupArgs;
import com.pulumi.azurenative.sql.FirewallRule;
import com.pulumi.azurenative.sql.FirewallRuleArgs;
import com.pulumi.azurenative.sql.SqlFunctions;
import com.pulumi.azurenative.sql.inputs.GetServerArgs;
import com.pulumi.azurenative.sql.outputs.GetServerResult;
import com.pulumi.azurenative.storage.BlobContainer;
import com.pulumi.azurenative.storage.BlobContainerArgs;
import com.pulumi.azurenative.storage.StorageAccount;
import com.pulumi.azurenative.storage.StorageAccountArgs;
import com.pulumi.azurenative.storage.enums.Kind;
import com.pulumi.azurenative.storage.enums.SkuName;
import com.pulumi.azurenative.storage.outputs.EndpointsResponse;
import com.pulumi.azurenative.web.AppServicePlan;
import com.pulumi.azurenative.web.AppServicePlanArgs;
import com.pulumi.azurenative.web.WebApp;
import com.pulumi.azurenative.web.WebAppArgs;
import com.pulumi.azurenative.web.enums.AuthenticationType;
import com.pulumi.azurenative.web.enums.FunctionsDeploymentStorageType;
import com.pulumi.azurenative.web.enums.ManagedServiceIdentityType;
import com.pulumi.azurenative.web.enums.RuntimeName;
import com.pulumi.azurenative.web.inputs.FunctionAppConfigArgs;
import com.pulumi.azurenative.web.inputs.FunctionsDeploymentArgs;
import com.pulumi.azurenative.web.inputs.FunctionsDeploymentStorageArgs;
import com.pulumi.azurenative.web.inputs.FunctionsDeploymentStorageAuthenticationArgs;
import com.pulumi.azurenative.web.inputs.FunctionsRuntimeArgs;
import com.pulumi.azurenative.web.inputs.FunctionsScaleAndConcurrencyArgs;
import com.pulumi.azurenative.web.inputs.ManagedServiceIdentityArgs;
import com.pulumi.azurenative.web.inputs.NameValuePairArgs;
import com.pulumi.azurenative.web.inputs.SiteConfigArgs;
import com.pulumi.azurenative.web.inputs.SkuDescriptionArgs;
import com.pulumi.command.local.Command;
import com.pulumi.command.local.CommandArgs;
import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
import com.pulumi.resources.Resource;
import java.io.File;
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
import java.util.stream.Stream;

/// An application built with the state machine, deployed to Azure Functions on the Flex Consumption plan with a
/// schema in a serverless Azure SQL database, or without a database, see [FunctionsAppArgs#database()]. The application
/// scales to zero, and so does the database after some time without connections.
///
/// The application is a container image like those of the apps, see [FunctionsAppArgs#image()]. It is run as a custom
/// handler, see [FunctionPackage]. The database, and the container registry for the migrate admin process, are not the
/// application's own: they are created by [SqlDatabase] and [ContainerRegistry], and may be shared by several
/// applications. Deploying an application with a database runs these steps, which need the Docker CLI and the Azure CLI
/// on the deploying machine, and the first one access to the database:
///
/// 1. [ProvisionDatabase] creates the database users of the application and of the migrate admin process, named after
///    the application, and the application's role.
/// 2. The image is pushed to a repository of the application in the registry, and run in Azure Container Instances to
///    run the migrate admin process. The deploying machine waits for it to exit.
/// 3. The Azure CLI deploys the package to the function app.
///
/// Each step runs again when its inputs change, for example the image for the last two steps. Deploying an application
/// without a database runs the last step only, without access to a database.
///
/// The database server allows Microsoft Entra authentication only. Its administrator is the principal the Azure CLI is
/// logged in as when the database was created, see [SqlDatabaseArgs#administrator()], and the first step logs in with
/// the access token of the principal deploying the application, which must be the same. The application and the
/// migrate admin process log in as user-assigned managed identities of their own, which have users in the database.
/// The migrate admin process may only create schemas and tables, so code from the image never runs with the rights of
/// the administrator.
///
/// The secret environment variables of the application, see [FunctionsAppArgs.Environment#secrets()], are kept in a
/// Key Vault of its own, and its app settings refer to them, see [SecretVault].
///
/// What the application writes to stdout is collected by Application Insights, and the events it writes for
/// monitoring raise alerts in Azure Monitor by their severity, see [EventAlert].
public class FunctionsApp extends ComponentResource {

  /// Storage Blob Data Owner, which the Functions host needs on its storage account
  private static final String STORAGE_BLOB_DATA_OWNER = "b7e6dc6d-f1e8-4753-8033-0f276bb0955b";
  /// AcrPull, which the migrate admin process needs on the registry to pull the image
  private static final String ACR_PULL = "7f951dda-4ed3-4680-a7ca-43fe172d538d";
  /// Gets an access token for Azure SQL for the principal the Azure CLI is logged in as
  private static final String DATABASE_ACCESS_TOKEN = "DATABASE_ACCESS_TOKEN=$(az account get-access-token"
      + " --resource https://database.windows.net/ --query accessToken --output tsv) && export DATABASE_ACCESS_TOKEN && ";
  /// Waits for the migrate admin process in Azure Container Instances to exit, at most 20 minutes, prints what it wrote,
  /// and fails unless it exited with 0
  static final String AWAIT_MIGRATION = """
      show() { az container show --resource-group "$RESOURCE_GROUP" --name "$CONTAINER_GROUP" --output tsv --query "containers[0].instanceView.currentState.$1"; }
      for i in $(seq 240); do
        state=$(show state) || exit 1
        [ "$state" = Terminated ] && break
        sleep 5
      done
      az container logs --resource-group "$RESOURCE_GROUP" --name "$CONTAINER_GROUP"
      if [ "$state" != Terminated ]; then
        echo "The migrate admin process did not exit within 20 minutes, its state is $state" >&2
        exit 1
      fi
      code=$(show exitCode) || exit 1
      if [ "$code" != 0 ]; then
        echo "The migrate admin process exited with $code" >&2
        exit 1
      fi
      """;

  private final Output<String> url;
  private final Output<String> resourceGroupName;
  private final Output<String> functionAppName;
  private final Optional<Output<String>> databaseServer;
  private final Optional<Output<String>> databaseName;
  private final Output<String> keyVaultName;
  private final Output<String> keyVaultUri;
  private final Output<DiagramModel.App> diagram;

  /// An application whose function app is named here, see [FunctionsAppName]
  ///
  /// @param name the name of the application, which its resources are named after: lower case letters, digits and
  ///     hyphens, starting with a letter, at most 40
  public FunctionsApp(String name, FunctionsAppArgs args, ComponentResourceOptions options) {
    this(new FunctionsAppName(name, options), args, options);
  }

  /// An application whose function app, and with it its URL, was named before, so that the program could give the URL
  /// to other applications, or to this one, in their [FunctionsAppArgs.Environment]
  ///
  /// @param appName the name of the application and its function app, see [FunctionsAppName]
  public FunctionsApp(FunctionsAppName appName, FunctionsAppArgs args, ComponentResourceOptions options) {
    super("tits:azure:FunctionsApp", appName.name(), options);
    String name = appName.name();

    FunctionsAppArgs.Database db = args.database();
    FunctionsAppArgs.Environment environmentArgs = args.environment();
    Path workDirectory = args.workDirectory() != null ? args.workDirectory() : Path.of("target", "azure", name);

    ContainerImage image;
    FunctionPackage functionPackage;
    if (DiagramModel.drawing) {
      // The diagram shows the image by its name only, and doesn't need Docker or the image
      image = new ContainerImage("sha256:" + "0".repeat(64), ContainerImage.PLATFORM, List.of(), List.of());
      functionPackage = new FunctionPackage(workDirectory.resolve("package.zip"), "0".repeat(64));
    } else {
      image = ContainerImage.inspect(args.image());
      Path imageDirectory = workDirectory.resolve(image.id().replace("sha256:", "").substring(0, 12));
      image.export(imageDirectory.resolve("rootfs"));
      functionPackage = FunctionPackage.build(
          imageDirectory.resolve("rootfs"),
          image.command(),
          args.functions().definitions(),
          args.functions().hostExtensions(),
          imageDirectory.resolve("package.zip")
      );
    }

    var group = new ResourceGroup(name, ResourceGroupArgs.Empty, child());

    // The function app is named by the program rather than by Pulumi, so that its URL is known before it is created
    // and can be given to the application
    Output<String> appHostName = appName.hostName();

    // The environment variables of the application and of the migrate admin process, which come after those of the
    // database
    Map<String, Output<String>> givenEnvironment = new LinkedHashMap<>();
    environmentArgs.variables().forEach((key, value) -> givenEnvironment.put(key, Output.of(value)));
    givenEnvironment.putAll(environmentArgs.outputs());
    environmentArgs.urlVariables().forEach(key -> givenEnvironment.put(key, appName.url()));
    Map<String, Output<String>> appEnvironment = new LinkedHashMap<>();
    // Resources the deployment of the package waits for, besides the function app's access to its storage
    List<Resource> deployDependencies = new ArrayList<>();
    // The identity the application reads its secrets as, and logs in to the database as, if it has one. It is
    // user-assigned, rather than the function app's system-assigned identity, as its client id is needed to create its
    // database user, and its access to the secrets must be granted before the function app resolves them.
    var identity = new UserAssignedIdentity(name, UserAssignedIdentityArgs.builder()
        .resourceGroupName(group.name())
        .build(), child());
    var vault = new SecretVault(name, group.name(), identity.principalId(), environmentArgs.secrets(), this);

    // Database

    if (db == null) {
      appEnvironment.putAll(givenEnvironment);
      this.databaseServer = Optional.empty();
      this.databaseName = Optional.empty();
    } else {
      // The diagram shows the rule, but not its address
      String deployerIp = db.deployerIp() != null ? db.deployerIp() : DiagramModel.drawing ? "0.0.0.0" : publicIp();
      Output<String> databaseGroup = db.databaseId().applyValue(SqlDatabase::resourceGroup);
      Output<String> serverName = db.databaseId().applyValue(SqlDatabase::serverName);
      Output<String> databaseName = db.databaseId().applyValue(SqlDatabase::databaseName);
      Output<String> serverHost = SqlFunctions.getServer(GetServerArgs.builder()
              .resourceGroupName(databaseGroup)
              .serverName(serverName)
              .build())
          .applyValue(GetServerResult::fullyQualifiedDomainName);
      // The server's rule letting through Azure services is the database's, while each application lets the machine
      // deploying it through, which may be another one for each
      var allowDeployer = new FirewallRule(name + "-deployer", FirewallRuleArgs.builder()
          .resourceGroupName(databaseGroup)
          .serverName(serverName)
          .startIpAddress(deployerIp)
          .endIpAddress(deployerIp)
          .build(), child());

      appEnvironment.put("DATABASE_HOST", serverHost);
      appEnvironment.put("DATABASE_NAME", databaseName);
      appEnvironment.put("DATABASE_SCHEMA", Output.of(db.schema()));
      appEnvironment.putAll(givenEnvironment);

      // The identity the migrate admin process logs in to the database as, and pulls the image from the registry as.
      // The deploying machine can't get tokens for a managed identity, so the migrate admin process runs in Azure.
      var migrateIdentity = new UserAssignedIdentity(name + "-migrate", UserAssignedIdentityArgs.builder()
          .resourceGroupName(group.name())
          .build(), child());

      // The users are named after the application, as the database may be shared with other applications
      var provision = new Command(name + "-provision-database", CommandArgs.builder()
          .create(DATABASE_ACCESS_TOKEN + shell(List.of(javaExecutable(), "-cp", classPath(), ProvisionDatabase.class.getName())))
          .environment(environment(Map.of(
              "DATABASE_HOST", serverHost,
              "DATABASE_NAME", databaseName,
              "DATABASE_USER", Output.of(name),
              "DATABASE_CLIENT_ID", identity.clientId(),
              "DATABASE_ROLE", Output.of(db.role()),
              "DATABASE_SCHEMA", Output.of(db.schema()),
              "DATABASE_MIGRATION_USER", Output.of(name + "-migrate"),
              "DATABASE_MIGRATION_CLIENT_ID", migrateIdentity.clientId()
          )))
          .build(), child(allowDeployer));

      // The image is pushed to the registry, which Azure Container Instances pulls it from, in a repository named after
      // the application, as the registry may be shared with other applications
      Output<String> registryName = db.registryId().applyValue(ContainerRegistry::registryName);
      Output<String> loginServer = ContainerregistryFunctions.getRegistry(GetRegistryArgs.builder()
              .resourceGroupName(db.registryId().applyValue(ContainerRegistry::resourceGroup))
              .registryName(registryName)
              .build())
          .applyValue(GetRegistryResult::loginServer);
      var registryAccess = new RoleAssignment(name + "-registry", RoleAssignmentArgs.builder()
          .scope(db.registryId())
          .roleDefinitionId(roleDefinition(ACR_PULL))
          .principalId(migrateIdentity.principalId())
          .principalType(PrincipalType.ServicePrincipal)
          .build(), child());
      // Tagged with the image id, so that a new image is pushed and migrated
      Output<String> remoteImage = Output.format("%s/%s:%s", loginServer, name, image.id().replace("sha256:", ""));
      var push = new Command(name + "-push-image", CommandArgs.builder()
          .create(shell(List.of("az", "acr", "login", "--name", "$REGISTRY")) + " && "
              + shell(List.of("docker", "tag", image.id(), "$IMAGE")) + " && "
              + shell(List.of("docker", "push", "$IMAGE")))
          .environment(environment(Map.of("REGISTRY", registryName, "IMAGE", remoteImage)))
          .build(), child());

      Map<String, Output<String>> migrateEnvironment = new LinkedHashMap<>(appEnvironment);
      migrateEnvironment.put("DATABASE_AUTHENTICATION", Output.of("ActiveDirectoryManagedIdentity"));
      migrateEnvironment.put("DATABASE_USER", migrateIdentity.clientId());
      migrateEnvironment.put("DATABASE_ROLE", Output.of(db.role()));
      // Runs once, and is replaced, and so run again, when anything about it changes, such as the image. The command
      // replaces the entry point of the image, unlike the arguments of docker run.
      var migrateContainer = new ContainerGroup(name + "-migrate", ContainerGroupArgs.builder()
          .resourceGroupName(group.name())
          .osType(OperatingSystemTypes.Linux)
          .restartPolicy(ContainerGroupRestartPolicy.Never)
          .identity(migrateIdentity.id().applyValue(id -> ContainerGroupIdentityArgs.builder()
              .type(ResourceIdentityType.UserAssigned)
              .userAssignedIdentities(List.of(id))
              .build()))
          .imageRegistryCredentials(Output.tuple(loginServer, migrateIdentity.id()).applyValue(r ->
              List.of(ImageRegistryCredentialArgs.builder().server(r.t1).identity(r.t2).build())))
          .containers(Output.tuple(remoteImage, environment(migrateEnvironment)).applyValue(c -> List.of(
              ContainerArgs.builder()
                  .name("migrate")
                  .image(c.t1)
                  .command(image.command(db.migrateArgs()))
                  .environmentVariables(c.t2.entrySet().stream()
                      .map(e -> EnvironmentVariableArgs.builder().name(e.getKey()).value(e.getValue()).build())
                      .toList())
                  .resources(ResourceRequirementsArgs.builder()
                      .requests(ResourceRequestsArgs.builder().cpu(1.0).memoryInGB(1.0).build())
                      .build())
                  .build())))
          .build(), CustomResourceOptions.builder()
          .parent(this)
          .dependsOn(provision, push, registryAccess)
          .replaceOnChanges("*")
          .build());
      var migration = new Command(name + "-migrate", CommandArgs.builder()
          .create(AWAIT_MIGRATION)
          .environment(environment(Map.of("RESOURCE_GROUP", group.name(), "CONTAINER_GROUP", migrateContainer.name())))
          .triggers(migrateContainer.id().applyValue(id -> List.<Object>of(id)))
          .build(), child(migrateContainer));
      this.databaseServer = Optional.of(serverHost);
      this.databaseName = Optional.of(databaseName);
      deployDependencies.add(migration);
    }

    // Function app

    // Storage account names are at most 24 lower case letters and digits, including the 8 random characters added
    String storageName = name.replace("-", "");
    storageName = storageName.substring(0, Math.min(16, storageName.length()));
    var storage = new StorageAccount(storageName, StorageAccountArgs.builder()
        .resourceGroupName(group.name())
        .kind(Kind.StorageV2)
        .sku(com.pulumi.azurenative.storage.inputs.SkuArgs.builder().name(SkuName.Standard_LRS).build())
        .allowBlobPublicAccess(false)
        .allowSharedKeyAccess(false)
        .minimumTlsVersion("TLS1_2")
        .build(), child());
    var packages = new BlobContainer(name + "-packages", BlobContainerArgs.builder()
        .resourceGroupName(group.name())
        .accountName(storage.name())
        .build(), child());
    var workspace = new Workspace(name, WorkspaceArgs.builder()
        .resourceGroupName(group.name())
        .sku(WorkspaceSkuArgs.builder().name(WorkspaceSkuNameEnum.PerGB2018).build())
        .retentionInDays(30)
        .build(), child());
    var insights = new Component(name, ComponentArgs.builder()
        .resourceGroupName(group.name())
        .kind("web")
        .applicationType(ApplicationType.Web)
        .workspaceResourceId(workspace.id())
        .build(), child());
    if (args.alerts().frequency() > 0)
      EventAlert.createAll(name, group.name(), insights.id(), args.alerts().emails(), args.alerts().frequency(), child());
    var plan = new AppServicePlan(name, AppServicePlanArgs.builder()
        .resourceGroupName(group.name())
        .kind("functionapp")
        .reserved(true)
        .sku(SkuDescriptionArgs.builder().name("FC1").tier("FlexConsumption").build())
        .build(), child());

    List<Output<NameValuePairArgs>> settings = new ArrayList<>();
    settings.add(setting("AzureWebJobsStorage__accountName", storage.name()));
    settings.add(setting("APPLICATIONINSIGHTS_CONNECTION_STRING", insights.connectionString()));
    appEnvironment.forEach((key, value) -> settings.add(setting(key, value)));
    if (db != null) {
      settings.add(setting("DATABASE_AUTHENTICATION", Output.of("ActiveDirectoryManagedIdentity")));
      settings.add(setting("DATABASE_USER", identity.clientId()));
    }

    // The secrets are kept in the vault, and the app settings refer to them
    Output<List<NameValuePairArgs>> secretSettings = vault.references().applyValue(e -> e.entrySet().stream()
        .map(s -> NameValuePairArgs.builder().name(s.getKey()).value(s.getValue()).build())
        .toList());

    var app = new WebApp(name, WebAppArgs.builder()
        .name(appName.appName())
        .resourceGroupName(group.name())
        .kind("functionapp,linux")
        .serverFarmId(plan.id())
        .httpsOnly(true)
        // The system-assigned identity accesses the storage account, and the user-assigned one the secrets and the
        // database
        .identity(ManagedServiceIdentityArgs.builder()
            .type(ManagedServiceIdentityType.SystemAssigned_UserAssigned)
            .userAssignedIdentities(identity.id().applyValue(List::of))
            .build())
        .keyVaultReferenceIdentity(identity.id())
        .siteConfig(Output.tuple(Output.all(settings), secretSettings).applyValue(s -> SiteConfigArgs.builder()
            .appSettings(Stream.concat(s.t1.stream(), s.t2.stream()).toList())
            .minTlsVersion("1.2")
            .build()))
        .functionAppConfig(FunctionAppConfigArgs.builder()
            .deployment(FunctionsDeploymentArgs.builder()
                .storage(FunctionsDeploymentStorageArgs.builder()
                    .type(FunctionsDeploymentStorageType.BlobContainer)
                    .value(Output.format("%s%s", storage.primaryEndpoints().applyValue(EndpointsResponse::blob),
                        packages.name()))
                    .authentication(FunctionsDeploymentStorageAuthenticationArgs.builder()
                        .type(AuthenticationType.SystemAssignedIdentity)
                        .build())
                    .build())
                .build())
            .runtime(FunctionsRuntimeArgs.builder().name(RuntimeName.Custom).version("1.0").build())
            .scaleAndConcurrency(FunctionsScaleAndConcurrencyArgs.builder()
                .instanceMemoryMB(args.scale().instanceMemory())
                .maximumInstanceCount(args.scale().maximumInstanceCount())
                .build())
            .build())
        .build(), child(vault.access()));
    var storageAccess = new RoleAssignment(name + "-storage", RoleAssignmentArgs.builder()
        .scope(storage.id())
        .roleDefinitionId(roleDefinition(STORAGE_BLOB_DATA_OWNER))
        .principalId(app.identity().applyValue(i -> i.orElseThrow().principalId()))
        .principalType(PrincipalType.ServicePrincipal)
        .build(), child());
    deployDependencies.add(storageAccess);

    new Command(name + "-deploy-package", CommandArgs.builder()
        .create(shell(List.of("az", "functionapp", "deployment", "source", "config-zip", "--resource-group",
            "$RESOURCE_GROUP", "--name", "$FUNCTION_APP", "--src", functionPackage.file().toAbsolutePath().toString())))
        .environment(environment(Map.of("RESOURCE_GROUP", group.name(), "FUNCTION_APP", app.name())))
        .triggers(functionPackage.sha256())
        .build(), child(deployDependencies.toArray(Resource[]::new)));

    this.url = Output.tuple(app.defaultHostName(), appHostName).applyValue(h -> {
      if (!h.t1.equals(h.t2))
        throw new IllegalStateException("The host name of the function app is " + h.t1 + ", not " + h.t2
            + " as given to the application");
      return "https://" + h.t1 + "/";
    });
    this.resourceGroupName = group.name();
    this.functionAppName = app.name();
    this.keyVaultName = vault.name();
    this.keyVaultUri = vault.uri();
    Output<Optional<String>> databaseId = db == null
        ? Output.of(Optional.empty())
        : db.databaseId().applyValue(Optional::of);
    this.diagram = Output.tuple(group.name(), appHostName, environment(appEnvironment), databaseId).applyValue(t ->
        new DiagramModel.App(name, args.image(), t.t1, t.t2, t.t3, t.t4));
    Map<String, Output<?>> outputs = new LinkedHashMap<>();
    outputs.put("url", url);
    outputs.put("resourceGroupName", resourceGroupName);
    outputs.put("functionAppName", functionAppName);
    databaseServer.ifPresent(server -> outputs.put("databaseServer", server));
    databaseName.ifPresent(database -> outputs.put("databaseName", database));
    outputs.put("keyVaultName", keyVaultName);
    outputs.put("keyVaultUri", keyVaultUri);
    registerOutputs(outputs);
  }

  public Output<String> url() {
    return url;
  }

  public Output<String> resourceGroupName() {
    return resourceGroupName;
  }

  public Output<String> functionAppName() {
    return functionAppName;
  }

  /// The name of the Key Vault which keeps the secret environment variables of the application
  public Output<String> keyVaultName() {
    return keyVaultName;
  }

  /// The URI of the Key Vault which keeps the secret environment variables of the application
  public Output<String> keyVaultUri() {
    return keyVaultUri;
  }

  /// The host name of the database server, or empty for an application without a database
  public Optional<Output<String>> databaseServer() {
    return databaseServer;
  }

  /// The name of the database, or empty for an application without a database
  public Optional<Output<String>> databaseName() {
    return databaseName;
  }

  /// What [DeploymentDiagram] draws of it
  Output<DiagramModel.App> diagram() {
    return diagram;
  }

  private CustomResourceOptions child(Resource... dependencies) {
    return CustomResourceOptions.builder().parent(this).dependsOn(dependencies).build();
  }

  private static Output<String> roleDefinition(String id) {
    return AuthorizationFunctions.getClientConfig().applyValue(c ->
        "/subscriptions/" + c.subscriptionId() + "/providers/Microsoft.Authorization/roleDefinitions/" + id);
  }

  private static Output<NameValuePairArgs> setting(String name, Output<String> value) {
    return value.applyValue(v -> NameValuePairArgs.builder().name(name).value(v).build());
  }

  private static Output<Map<String, String>> environment(Map<String, Output<String>> environment) {
    List<String> keys = List.copyOf(environment.keySet());
    return Output.all(keys.stream().map(environment::get).toList()).applyValue(values -> {
      Map<String, String> map = new LinkedHashMap<>();
      for (int i = 0; i < keys.size(); i++)
        map.put(keys.get(i), values.get(i));
      return map;
    });
  }

  /// A shell command line running the given command. Arguments starting with `$` are environment variables.
  private static String shell(List<String> command) {
    return command.stream()
        .map(a -> a.startsWith("$") ? "\"" + a + "\"" : "'" + a.replace("'", "'\\''") + "'")
        .collect(joining(" "));
  }

  /// The public IP address of the deploying machine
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

  private static String javaExecutable() {
    return Path.of(System.getProperty("java.home"), "bin", "java").toString();
  }

  private static String classPath() {
    return Stream.of(System.getProperty("java.class.path").split(File.pathSeparator))
        .map(p -> Path.of(p).toAbsolutePath().toString())
        .collect(joining(File.pathSeparator));
  }

}
