package com.github.thxmasj.backend.deploy;

import com.pulumi.azurenative.authorization.AuthorizationFunctions;
import com.pulumi.azurenative.resources.ResourceGroup;
import com.pulumi.azurenative.resources.ResourceGroupArgs;
import com.pulumi.azurenative.sql.Database;
import com.pulumi.azurenative.sql.DatabaseArgs;
import com.pulumi.azurenative.sql.FirewallRule;
import com.pulumi.azurenative.sql.FirewallRuleArgs;
import com.pulumi.azurenative.sql.Server;
import com.pulumi.azurenative.sql.ServerArgs;
import com.pulumi.azurenative.sql.enums.AdministratorType;
import com.pulumi.azurenative.sql.enums.FreeLimitExhaustionBehavior;
import com.pulumi.azurenative.sql.enums.MinimalTlsVersion;
import com.pulumi.azurenative.sql.enums.PrincipalType;
import com.pulumi.azurenative.sql.inputs.ServerExternalAdministratorArgs;
import com.pulumi.azurenative.sql.inputs.SkuArgs;
import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// An Azure SQL server with a serverless database, which one or more applications, deployed as a [FunctionsApp] each,
/// keep their state in, each in a schema of its own, see [FunctionsAppArgs.Database]. It is in a resource group of its
/// own, so that the applications may be deployed and destroyed independently of it.
///
/// The server allows Microsoft Entra authentication only. Its administrator is the principal the Azure CLI is logged in
/// as, see [SqlDatabaseArgs#administrator()]. Its firewall lets through Azure services, such as the function apps; each
/// application lets the machine deploying it through with a rule of its own.
public final class SqlDatabase extends ComponentResource {

  private static final Pattern DATABASE_ID = Pattern.compile(
      "/subscriptions/[^/]+/resourceGroups/([^/]+)/providers/Microsoft\\.Sql/servers/([^/]+)/databases/([^/]+)",
      Pattern.CASE_INSENSITIVE);
  private static final double GB = 1024.0 * 1024 * 1024;

  private final Output<String> databaseId;
  private final Output<DiagramModel.Database> diagram;

  /// @param name the name the resources are named after: lower case letters, digits and hyphens, starting with a
  ///     letter, at most 40
  public SqlDatabase(String name, SqlDatabaseArgs args, ComponentResourceOptions options) {
    super("tits:azure:SqlDatabase", name, options);
    if (!name.matches("[a-z][a-z0-9-]{0,39}"))
      throw new IllegalArgumentException("Name must be lower case letters, digits and hyphens, but is " + name);
    // The diagram shows nothing of the administrator, and doesn't need the Azure CLI
    DatabaseAdministrator administrator = args.administrator() != null ? args.administrator()
        : DiagramModel.drawing ? new DatabaseAdministrator("administrator", PrincipalType.User)
        : DatabaseAdministrator.azureCli();

    var child = CustomResourceOptions.builder().parent(this).build();
    var group = new ResourceGroup(name, ResourceGroupArgs.Empty, child);
    // Pulumi adds a random suffix to the name, which must be globally unique, as it is the first label of the host name
    var server = new Server(name, ServerArgs.builder()
        .resourceGroupName(group.name())
        .version("12.0")
        .administrators(AuthorizationFunctions.getClientConfig().applyValue(c ->
            ServerExternalAdministratorArgs.builder()
                .administratorType(AdministratorType.ActiveDirectory)
                .azureADOnlyAuthentication(true)
                .login(administrator.login())
                .principalType(administrator.principalType())
                .sid(c.objectId())
                .tenantId(c.tenantId())
                .build()))
        .minimalTlsVersion(MinimalTlsVersion._1_2)
        .build(), child);
    var databaseArgs = DatabaseArgs.builder()
        .resourceGroupName(group.name())
        .serverName(server.name())
        .sku(SkuArgs.builder()
            .name("GP_S_Gen5")
            .tier("GeneralPurpose")
            .family("Gen5")
            .capacity(args.maxCapacity())
            .build())
        .minCapacity(args.minCapacity())
        .collation(args.collation())
        .requestedBackupStorageRedundancy("Local");
    // Azure refuses a delay other than its default for a free database, which SqlDatabaseArgs leaves at 0
    if (args.autoPauseDelay() != 0)
      databaseArgs.autoPauseDelay(args.autoPauseDelay());
    if (args.maxSize() > 0)
      databaseArgs.maxSizeBytes(args.maxSize() * GB);
    if (args.useFreeLimit())
      databaseArgs.useFreeLimit(true).freeLimitExhaustionBehavior(switch (args.freeLimitExhaustionBehavior()) {
        case AUTO_PAUSE -> FreeLimitExhaustionBehavior.AutoPause;
        case BILL_OVER_USAGE -> FreeLimitExhaustionBehavior.BillOverUsage;
      });
    var database = new Database(name, databaseArgs.build(), child);
    // The start and end address 0.0.0.0 allows connections from Azure services, like the function apps
    var allowAzure = new FirewallRule(name + "-azure", FirewallRuleArgs.builder()
        .resourceGroupName(group.name())
        .serverName(server.name())
        .startIpAddress("0.0.0.0")
        .endIpAddress("0.0.0.0")
        .build(), child);

    // Known once Azure services are let through, so that the applications given it can reach the database
    this.databaseId = Output.tuple(database.id(), allowAzure.id()).applyValue(t -> t.t1);
    this.diagram = Output.tuple(group.name(), server.name(), database.name(), databaseId).applyValue(t ->
        new DiagramModel.Database(name, t.t1, t.t2, t.t3, t.t4));
    registerOutputs(Map.of("databaseId", databaseId));
  }

  /// The resource id of the database, which [FunctionsAppArgs.Database] takes, also in a stack of its own
  public Output<String> databaseId() {
    return databaseId;
  }

  /// What [DeploymentDiagram] draws of it
  Output<DiagramModel.Database> diagram() {
    return diagram;
  }

  static String resourceGroup(String databaseId) {
    return parse(databaseId).group(1);
  }

  static String serverName(String databaseId) {
    return parse(databaseId).group(2);
  }

  static String databaseName(String databaseId) {
    return parse(databaseId).group(3);
  }

  private static Matcher parse(String databaseId) {
    Matcher matcher = DATABASE_ID.matcher(databaseId);
    if (!matcher.matches())
      throw new IllegalArgumentException("Not the resource id of an Azure SQL database: " + databaseId);
    return matcher;
  }

}
