package com.github.thxmasj.backend.deploy;

import static java.util.stream.Collectors.joining;

import com.pulumi.azurenative.applicationinsights.Component;
import com.pulumi.azurenative.applicationinsights.ComponentArgs;
import com.pulumi.azurenative.applicationinsights.enums.ApplicationType;
import com.pulumi.azurenative.authorization.AuthorizationFunctions;
import com.pulumi.azurenative.authorization.RoleAssignment;
import com.pulumi.azurenative.authorization.RoleAssignmentArgs;
import com.pulumi.azurenative.authorization.enums.PrincipalType;
import com.pulumi.azurenative.managedidentity.ManagedidentityFunctions;
import com.pulumi.azurenative.managedidentity.UserAssignedIdentity;
import com.pulumi.azurenative.managedidentity.UserAssignedIdentityArgs;
import com.pulumi.azurenative.managedidentity.inputs.GetUserAssignedIdentityArgs;
import com.pulumi.azurenative.managedidentity.outputs.GetUserAssignedIdentityResult;
import com.pulumi.azurenative.operationalinsights.Workspace;
import com.pulumi.azurenative.operationalinsights.WorkspaceArgs;
import com.pulumi.azurenative.operationalinsights.enums.WorkspaceSkuNameEnum;
import com.pulumi.azurenative.operationalinsights.inputs.WorkspaceSkuArgs;
import com.pulumi.azurenative.resources.ResourceGroup;
import com.pulumi.azurenative.resources.ResourceGroupArgs;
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
import com.pulumi.azurenative.web.enums.DefaultAction;
import com.pulumi.azurenative.web.enums.FunctionsDeploymentStorageType;
import com.pulumi.azurenative.web.enums.ManagedServiceIdentityType;
import com.pulumi.azurenative.web.enums.RuntimeName;
import com.pulumi.azurenative.web.inputs.FunctionAppConfigArgs;
import com.pulumi.azurenative.web.inputs.FunctionsDeploymentArgs;
import com.pulumi.azurenative.web.inputs.FunctionsDeploymentStorageArgs;
import com.pulumi.azurenative.web.inputs.FunctionsDeploymentStorageAuthenticationArgs;
import com.pulumi.azurenative.web.inputs.FunctionsRuntimeArgs;
import com.pulumi.azurenative.web.inputs.FunctionsScaleAndConcurrencyArgs;
import com.pulumi.azurenative.web.inputs.IpSecurityRestrictionArgs;
import com.pulumi.azurenative.web.inputs.ManagedServiceIdentityArgs;
import com.pulumi.azurenative.web.inputs.NameValuePairArgs;
import com.pulumi.azurenative.web.inputs.SiteConfigArgs;
import com.pulumi.azurenative.web.inputs.SkuDescriptionArgs;
import com.pulumi.command.local.Command;
import com.pulumi.command.local.CommandArgs;
import com.pulumi.core.Either;
import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
import com.pulumi.resources.Resource;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/// An application built with the state machine, deployed to Azure Functions on the Flex Consumption plan with a
/// schema in a serverless Azure SQL database, or without a database, see [FunctionsAppArgs#database()]. The application
/// scales to zero, and so does the database after some time without connections.
///
/// The application is a container image like those of the apps, see [FunctionsAppArgs#image()]. It is run as a custom
/// handler, see [FunctionPackage]. The database is not the application's own: it is created by [SqlDatabase], and may
/// be shared by several applications. Deploying an application with a database runs these steps, which need the Docker
/// CLI, the Azure CLI and `curl` on the deploying machine, but no access to the database:
///
/// 1. The Azure CLI deploys the package provisioning the database to a function app of its own, built from the image
///    of [ProvisionDatabase], see [FunctionsAppArgs.Database#provisionImage()], and the deploying machine calls its
///    function, which creates the database users of the application and of the migrate admin process, named after the
///    application, and the application's role.
/// 2. The Azure CLI deploys the package of the migrate admin process to a function app of its own, see
///    [FunctionPackage#buildMigration(java.nio.file.Path, List, java.nio.file.Path)], and the deploying machine calls
///    its function, which runs the migrate admin process and answers when it has exited.
/// 3. The Azure CLI deploys the package to the function app.
///
/// Each step runs again when its inputs change, for example the image for the last two steps. Deploying an application
/// without a database runs the last step only.
///
/// The database server allows Microsoft Entra authentication only. Its administrator is a user-assigned managed
/// identity of the database, see [SqlDatabase], which the function app provisioning the database has, and logs in as.
/// The application and the migrate admin process log in as user-assigned managed identities of their own, which have
/// users in the database. The migrate admin process may only create schemas and tables, and the function app
/// provisioning the database runs nothing from the application's image, so code from the image never runs with the
/// rights of the administrator. The deploying machine is the only one let through to the function apps of the first two
/// steps, which require a function key as well.
///
/// The secret environment variables of the application, see [FunctionsAppArgs.Environment#secrets()], are kept in a
/// Key Vault of its own, and its app settings refer to them, see [SecretVault].
///
/// The function apps may be integrated with a [VirtualNetwork], see [FunctionsAppArgs#virtualNetworkId()], which they
/// then send their outbound traffic through, and reach a database with a private endpoint in.
///
/// What the application writes to stdout is collected by Application Insights, and the events it writes for
/// monitoring raise alerts in Azure Monitor by their severity, see [EventAlert].
public class FunctionsApp extends ComponentResource {

  /// Storage Blob Data Owner, which the Functions host needs on its storage account
  private static final String STORAGE_BLOB_DATA_OWNER = "b7e6dc6d-f1e8-4753-8033-0f276bb0955b";
  /// Calls the function of the migrate admin process with a function key of its function app, prints what the process
  /// wrote, and fails unless it exited with 0. See [#call(String, String)].
  static final String RUN_MIGRATION = call(FunctionPackage.MIGRATE_ROUTE, "the migrate admin process");
  /// Calls the function provisioning the database, as [#RUN_MIGRATION] calls that of the migrate admin process
  static final String PROVISION = call(FunctionPackage.PROVISION_ROUTE, "the provisioning of the database");

  /// A script calling the function at the route of the function app `$FUNCTION_APP`, at `$HOST`, with a function key,
  /// which prints what the function answered, and fails unless the exit status it answered with is 0. The function key
  /// is there once the host has started, and the function once the host has found it, which may take minutes after the
  /// package is deployed, so both are waited for. The call is repeated while the function isn't there, but not once it
  /// answered: a migration which ran isn't run again.
  ///
  /// @param what what the function app runs, in the messages of the script
  private static String call(String route, String what) {
    return """
      key=
      for i in $(seq 30); do
        key=$(az functionapp keys list --resource-group "$RESOURCE_GROUP" --name "$FUNCTION_APP" --query functionKeys.default --output tsv) && [ -n "$key" ] && break
        key=
        sleep 10
      done
      if [ -z "$key" ]; then
        echo "The function app $FUNCTION_APP of %2$s has no function key" >&2
        exit 1
      fi
      headers=$(mktemp) && body=$(mktemp) || exit 1
      trap 'rm -f "$headers" "$body"' EXIT
      status=
      for i in $(seq 30); do
        http=$(curl --ipv4 --silent --show-error --max-time 240 --request POST --header "x-functions-key: $key" \\
          --dump-header "$headers" --output "$body" --write-out '%%{http_code}' "https://$HOST/%1$s")
        result=$?
        status=$(tr -d '\\r' < "$headers" | tr 'A-Z' 'a-z' | sed -n 's/^%3$s: *//p')
        [ -n "$status" ] && break
        case "$result:$http" in
          0:404|0:502|0:503|6:*|7:*|35:*|52:*|56:*) sleep 10 ;;
          28:*)
            echo "The function app $FUNCTION_APP of %2$s did not answer within 240 seconds" >&2
            exit 1 ;;
          *)
            cat "$body"
            echo "The function app $FUNCTION_APP of %2$s answered $http" >&2
            exit 1 ;;
        esac
      done
      if [ -z "$status" ]; then
        echo "The function of %2$s wasn't there within 5 minutes" >&2
        exit 1
      fi
      cat "$body"
      if [ "$status" != 0 ]; then
        echo "$FUNCTION_APP: %2$s exited with $status" >&2
        exit 1
      fi
      """.formatted(route, what, FunctionPackage.EXIT_STATUS_HEADER.toLowerCase(Locale.ROOT));
  }

  /// A script deploying the package to the function app `$FUNCTION_APP` in `$RESOURCE_GROUP`. The function app
  /// uploads the package to its storage account with its system-assigned identity, whose role on the account, see
  /// [#storageAccess(String, StorageAccount, WebApp)], Azure applies minutes after it was assigned, so the upload is
  /// repeated for up to 5 minutes while the storage account refuses it with 403. Any other failure fails at once.
  static String deployPackage(FunctionPackage functionPackage) {
    return """
      output=$(mktemp) || exit 1
      trap 'rm -f "$output"' EXIT
      for i in $(seq 30); do
        %s > "$output" 2>&1 && { cat "$output"; exit 0; }
        grep -q 'BlobUploadFailedException.*403' "$output" || break
        echo "The storage account of $FUNCTION_APP refused the package, as the role of the function app may not apply yet" >&2
        sleep 10
      done
      cat "$output" >&2
      exit 1
      """.formatted(shell(List.of("az", "functionapp", "deployment", "source", "config-zip", "--resource-group",
        "$RESOURCE_GROUP", "--name", "$FUNCTION_APP", "--src", functionPackage.file().toAbsolutePath().toString())));
  }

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

    FunctionPackage functionPackage;
    // The packages of the migrate admin process and of provisioning, for an application with a database
    FunctionPackage migratePackage = null;
    FunctionPackage provisionPackage = null;
    if (DiagramModel.drawing) {
      // The diagram shows the images by their names only, and doesn't need Docker or the images
      functionPackage = new FunctionPackage(workDirectory.resolve("package.zip"), "0".repeat(64));
      if (db != null) {
        migratePackage = new FunctionPackage(workDirectory.resolve("migrate.zip"), "0".repeat(64));
        provisionPackage = new FunctionPackage(workDirectory.resolve("provision.zip"), "0".repeat(64));
      }
    } else {
      ContainerImage image = ContainerImage.inspect(args.image());
      Path imageDirectory = workDirectory.resolve(image.id().replace("sha256:", "").substring(0, 12));
      image.export(imageDirectory.resolve("rootfs"));
      functionPackage = FunctionPackage.build(
          imageDirectory.resolve("rootfs"),
          image.command(),
          args.functions().definitions(),
          args.functions().hostExtensions(),
          imageDirectory.resolve("package.zip")
      );
      if (db != null) {
        migratePackage = FunctionPackage.buildMigration(
            imageDirectory.resolve("rootfs"),
            image.command(db.migrateArgs()),
            imageDirectory.resolve("migrate.zip")
        );
        ContainerImage provisionImage = ContainerImage.inspect(db.provisionImage());
        Path provisionDirectory = workDirectory.resolve("provision")
            .resolve(provisionImage.id().replace("sha256:", "").substring(0, 12));
        provisionImage.export(provisionDirectory.resolve("rootfs"));
        provisionPackage = FunctionPackage.buildProvisioning(
            provisionDirectory.resolve("rootfs"),
            provisionImage.command(),
            provisionDirectory.resolve("provision.zip")
        );
      }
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
    // What the function apps provisioning the database and running the migrate admin process are created with, for an
    // application with a database, and the only address let through to them
    AdminApp provisioning = null;
    AdminApp migration = null;
    String deployerIp = null;
    // The identity the application reads its secrets as, and logs in to the database as, if it has one. It is
    // user-assigned, rather than the function app's system-assigned identity, as its client id is needed to create its
    // database user, and its access to the secrets must be granted before the function app resolves them.
    var identity = new UserAssignedIdentity(name, UserAssignedIdentityArgs.builder()
        .resourceGroupName(group.name())
        .build(), child());
    var vault = new SecretVault(name, group.name(), null, identity.principalId(), environmentArgs.secrets(), this);

    // Database

    if (db == null) {
      appEnvironment.putAll(givenEnvironment);
      this.databaseServer = Optional.empty();
      this.databaseName = Optional.empty();
    } else {
      // The diagram doesn't show the address
      deployerIp = db.deployerIp() != null ? db.deployerIp() : DiagramModel.drawing ? "0.0.0.0" : publicIp();
      Output<String> databaseGroup = db.databaseId().applyValue(SqlDatabase::resourceGroup);
      Output<String> serverName = db.databaseId().applyValue(SqlDatabase::serverName);
      Output<String> databaseName = db.databaseId().applyValue(SqlDatabase::databaseName);
      Output<String> serverHost = SqlFunctions.getServer(GetServerArgs.builder()
              .resourceGroupName(databaseGroup)
              .serverName(serverName)
              .build())
          .applyValue(GetServerResult::fullyQualifiedDomainName);
      appEnvironment.put("DATABASE_HOST", serverHost);
      appEnvironment.put("DATABASE_NAME", databaseName);
      appEnvironment.put("DATABASE_SCHEMA", Output.of(db.schema()));
      appEnvironment.putAll(givenEnvironment);

      // The identity the migrate admin process logs in to the database as. The deploying machine can't get tokens for a
      // managed identity, so the migrate admin process runs in Azure, in a function app of its own.
      var migrateIdentity = new UserAssignedIdentity(name + "-migrate", UserAssignedIdentityArgs.builder()
          .resourceGroupName(group.name())
          .build(), child());

      // The administrator of the server, which the database's resource group has, see SqlDatabase, also when the
      // database is of another stack. Its client id is looked up once the database can be reached.
      Output<String> administratorId = db.databaseId().applyValue(SqlDatabase::administratorId);
      Output<String> administratorClientId = ManagedidentityFunctions.getUserAssignedIdentity(
              GetUserAssignedIdentityArgs.builder()
                  .resourceGroupName(databaseGroup)
                  .resourceName(SqlDatabase.ADMINISTRATOR)
                  .build())
          .applyValue(GetUserAssignedIdentityResult::clientId);

      // The users are named after the application, as the database may be shared with other applications
      Map<String, Output<String>> provisionEnvironment = new LinkedHashMap<>();
      provisionEnvironment.put("DATABASE_HOST", serverHost);
      provisionEnvironment.put("DATABASE_NAME", databaseName);
      provisionEnvironment.put("DATABASE_USER", Output.of(name));
      provisionEnvironment.put("DATABASE_CLIENT_ID", identity.clientId());
      provisionEnvironment.put("DATABASE_ROLE", Output.of(db.role()));
      provisionEnvironment.put("DATABASE_SCHEMA", Output.of(db.schema()));
      provisionEnvironment.put("DATABASE_MIGRATION_USER", Output.of(name + "-migrate"));
      provisionEnvironment.put("DATABASE_MIGRATION_CLIENT_ID", migrateIdentity.clientId());
      provisionEnvironment.put("DATABASE_ADMINISTRATOR_CLIENT_ID", administratorClientId);
      provisioning = new AdminApp(name + "-provision", storageName(name, "prv"), "the provisioning of the database",
          FunctionsRuntimeArgs.builder().name(RuntimeName.Custom).version("1.0").build(), provisionPackage,
          administratorId, provisionEnvironment, PROVISION);

      Map<String, Output<String>> migrateEnvironment = new LinkedHashMap<>(appEnvironment);
      migrateEnvironment.put("DATABASE_AUTHENTICATION", Output.of("ActiveDirectoryManagedIdentity"));
      migrateEnvironment.put("DATABASE_USER", migrateIdentity.clientId());
      migrateEnvironment.put("DATABASE_ROLE", Output.of(db.role()));
      migration = new AdminApp(name + "-migrate", storageName(name, "mig"), "the migrate admin process",
          FunctionsRuntimeArgs.builder().name(RuntimeName.Python).version("3.12").build(), migratePackage,
          migrateIdentity.id(), migrateEnvironment, RUN_MIGRATION);
      this.databaseServer = Optional.of(serverHost);
      this.databaseName = Optional.of(databaseName);
    }

    // Function app

    var storage = storageAccount(storageName(name, ""), group.name());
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
    if (db != null) {
      // The migrate admin process runs once the users it logs in as are there
      Command provision = adminApp(group.name(), insights, provisioning, deployerIp, args.virtualNetworkId());
      deployDependencies.add(adminApp(group.name(), insights, migration, deployerIp, args.virtualNetworkId(),
          provision));
    }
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

    var appArgs = WebAppArgs.builder()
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
            .build());
    if (args.virtualNetworkId() != null)
      appArgs.virtualNetworkSubnetId(args.virtualNetworkId().applyValue(VirtualNetwork::functionsSubnetId));
    var app = new WebApp(name, appArgs.build(), child(vault.access()));
    deployDependencies.add(storageAccess(name + "-storage", storage, app));

    new Command(name + "-deploy-package", CommandArgs.builder()
        .create(deployPackage(functionPackage))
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
    Output<Optional<String>> virtualNetworkId = args.virtualNetworkId() == null
        ? Output.of(Optional.empty())
        : args.virtualNetworkId().applyValue(Optional::of);
    Optional<String> provisionImage = Optional.ofNullable(db).map(FunctionsAppArgs.Database::provisionImage);
    this.diagram = Output.tuple(group.name(), vault.name(), appHostName, environment(appEnvironment), databaseId,
            virtualNetworkId)
        .applyValue(t -> new DiagramModel.App(name, false, args.image(), t.t1, t.t2, t.t3, t.t4, t.t5, provisionImage,
            t.t6));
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

  /// What a function app run by the deployment with the rights of a managed identity, rather than serving the
  /// application, is created with: that provisioning the database, or that running the migrate admin process
  ///
  /// @param name the name of the function app, which its resources are named after
  /// @param storageName the name of its storage account, see [#storageName(String, String)]
  /// @param what what it runs, as the descriptions of its resources and the messages of the call say
  /// @param runtime the runtime of its package
  /// @param functionPackage its package
  /// @param identityId the resource id of the user-assigned identity it has, besides its system-assigned one
  /// @param environment its app settings, besides those of the Functions host
  /// @param call the script calling its function, see [#call(String, String)]
  private record AdminApp(
      String name,
      String storageName,
      String what,
      FunctionsRuntimeArgs runtime,
      FunctionPackage functionPackage,
      Output<String> identityId,
      Map<String, Output<String>> environment,
      String call
  ) {}

  /// Creates the function app, on a Flex Consumption plan of its own, deploys its package, and calls its function. Its
  /// function app has its own identity, not that of the application, and lets only the deploying machine through.
  ///
  /// @param deployerIp the public IP address of the deploying machine, the only one let through to the function app
  /// @param after what calling the function waits for
  /// @return the call of its function, which runs again with a new package, and when its environment changes
  private Command adminApp(Output<String> group, Component insights, AdminApp adminApp, String deployerIp,
      Output<String> virtualNetworkId, Resource... after) {
    String appName = adminApp.name();
    var storage = storageAccount(adminApp.storageName(), group);
    var packages = new BlobContainer(appName + "-packages", BlobContainerArgs.builder()
        .resourceGroupName(group)
        .accountName(storage.name())
        .build(), child());
    var plan = new AppServicePlan(appName, AppServicePlanArgs.builder()
        .resourceGroupName(group)
        .kind("functionapp")
        .reserved(true)
        .sku(SkuDescriptionArgs.builder().name("FC1").tier("FlexConsumption").build())
        .build(), child());
    List<Output<NameValuePairArgs>> settings = new ArrayList<>();
    settings.add(setting("AzureWebJobsStorage__accountName", storage.name()));
    settings.add(setting("APPLICATIONINSIGHTS_CONNECTION_STRING", insights.connectionString()));
    adminApp.environment().forEach((key, value) -> settings.add(setting(key, value)));
    var appArgs = WebAppArgs.builder()
        .resourceGroupName(group)
        .kind("functionapp,linux")
        .serverFarmId(plan.id())
        .httpsOnly(true)
        // The system-assigned identity accesses the storage account, and the user-assigned one the database
        .identity(ManagedServiceIdentityArgs.builder()
            .type(ManagedServiceIdentityType.SystemAssigned_UserAssigned)
            .userAssignedIdentities(adminApp.identityId().applyValue(List::of))
            .build())
        .siteConfig(Output.all(settings).applyValue(s -> SiteConfigArgs.builder()
            .appSettings(s)
            .minTlsVersion("1.2")
            .ipSecurityRestrictions(IpSecurityRestrictionArgs.builder()
                .name("deployer")
                .ipAddress(deployerIp + "/32")
                .action("Allow")
                .priority(100)
                .build())
            .ipSecurityRestrictionsDefaultAction(Either.ofRight(DefaultAction.Deny))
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
            .runtime(adminApp.runtime())
            // One call at a time, on the smallest instance
            .scaleAndConcurrency(FunctionsScaleAndConcurrencyArgs.builder()
                .instanceMemoryMB(512)
                .maximumInstanceCount(1)
                .build())
            .build());
    if (virtualNetworkId != null)
      appArgs.virtualNetworkSubnetId(virtualNetworkId.applyValue(VirtualNetwork::functionsSubnetId));
    var app = new WebApp(appName, appArgs.build(), child());
    var storageAccess = storageAccess(appName + "-storage", storage, app);
    var deploy = new Command(appName + "-deploy-package", CommandArgs.builder()
        .create(deployPackage(adminApp.functionPackage()))
        .environment(environment(Map.of("RESOURCE_GROUP", group, "FUNCTION_APP", app.name())))
        .triggers(adminApp.functionPackage().sha256())
        .build(), child(storageAccess));
    List<Resource> dependencies = new ArrayList<>(List.of(after));
    dependencies.addFirst(deploy);
    return new Command(appName, CommandArgs.builder()
        .create(adminApp.call())
        .environment(environment(Map.of("RESOURCE_GROUP", group, "FUNCTION_APP", app.name(),
            "HOST", app.defaultHostName())))
        .triggers(Output.tuple(app.id(), environment(adminApp.environment())).applyValue(t ->
            List.<Object>of(adminApp.functionPackage().sha256(), t.t1, t.t2)))
        .build(), child(dependencies.toArray(Resource[]::new)));
  }

  /// A storage account for the Functions host and the deployment package of a function app, which the function app
  /// accesses with its system-assigned identity, see [#storageAccess(String, StorageAccount, WebApp)]
  private StorageAccount storageAccount(String name, Output<String> group) {
    return new StorageAccount(name, StorageAccountArgs.builder()
        .resourceGroupName(group)
        .kind(Kind.StorageV2)
        .sku(com.pulumi.azurenative.storage.inputs.SkuArgs.builder().name(SkuName.Standard_LRS).build())
        .allowBlobPublicAccess(false)
        .allowSharedKeyAccess(false)
        .minimumTlsVersion("TLS1_2")
        .build(), child());
  }

  /// The name of a storage account of the application, which the account is named after with a random suffix: at most
  /// 24 lower case letters and digits, including the 8 random characters added, so the application's name without
  /// hyphens, shortened to leave room for the suffix given
  private static String storageName(String name, String suffix) {
    String storageName = name.replace("-", "");
    return storageName.substring(0, Math.min(16 - suffix.length(), storageName.length())) + suffix;
  }

  /// The function app's access to its storage account, which it must have before its package is deployed
  private RoleAssignment storageAccess(String name, StorageAccount storage, WebApp app) {
    return new RoleAssignment(name, RoleAssignmentArgs.builder()
        .scope(storage.id())
        .roleDefinitionId(roleDefinition(STORAGE_BLOB_DATA_OWNER))
        .principalId(app.identity().applyValue(i -> i.orElseThrow().principalId()))
        .principalType(PrincipalType.ServicePrincipal)
        .build(), child());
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

  /// The values of the environment, once they are all known
  static Output<Map<String, String>> environment(Map<String, Output<String>> environment) {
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

}
