package com.github.thxmasj.backend.deploy;

import com.pulumi.azurenative.managedidentity.UserAssignedIdentity;
import com.pulumi.azurenative.managedidentity.UserAssignedIdentityArgs;
import com.pulumi.azurenative.network.PrivateDnsZoneGroup;
import com.pulumi.azurenative.network.PrivateDnsZoneGroupArgs;
import com.pulumi.azurenative.network.PrivateEndpoint;
import com.pulumi.azurenative.network.PrivateEndpointArgs;
import com.pulumi.azurenative.network.inputs.PrivateDnsZoneConfigArgs;
import com.pulumi.azurenative.network.inputs.PrivateLinkServiceConnectionArgs;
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
import com.pulumi.azurenative.sql.enums.ServerPublicNetworkAccessFlag;
import com.pulumi.azurenative.sql.inputs.ServerExternalAdministratorArgs;
import com.pulumi.azurenative.sql.inputs.SkuArgs;
import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// An Azure SQL server with a serverless database, which one or more applications, deployed as a [FunctionsApp] each,
/// keep their state in, each in a schema of its own, see [FunctionsAppArgs.Database]. It is in a resource group of its
/// own, so that the applications may be deployed and destroyed independently of it.
///
/// The server allows Microsoft Entra authentication only. Its administrator is a user-assigned managed identity of its
/// own, [#ADMINISTRATOR], in its resource group, which each application provisions the database as, from a function
/// app of its own that has the identity, see [ProvisionDatabase]. No principal outside Azure, such as the one deploying,
/// logs in to the database. The function apps reach the server
///
/// - through the firewall, which lets through Azure services, those of every Azure customer, and nothing else, or
/// - in a virtual network given in [SqlDatabaseArgs#virtualNetworkId()], at a private endpoint of the server in its
///   subnet of private endpoints, whose address the network's private DNS zone resolves the server's host name to. The
///   server's public endpoint is then disabled, so only the function apps integrated with the network reach it.
public final class SqlDatabase extends ComponentResource {

  private static final Pattern DATABASE_ID = Pattern.compile(
      "(/subscriptions/[^/]+/resourceGroups/([^/]+))/providers/Microsoft\\.Sql/servers/([^/]+)/databases/([^/]+)",
      Pattern.CASE_INSENSITIVE);
  private static final double GB = 1024.0 * 1024 * 1024;
  /// The name of the user-assigned managed identity that is the server's Microsoft Entra administrator, in the resource
  /// group of the database, which holds nothing else of the kind
  static final String ADMINISTRATOR = "sql-administrator";

  private final Output<String> databaseId;
  private final Output<DiagramModel.Database> diagram;

  /// @param name the name the resources are named after: lower case letters, digits and hyphens, starting with a
  ///     letter, at most 40
  public SqlDatabase(String name, SqlDatabaseArgs args, ComponentResourceOptions options) {
    super("tits:azure:SqlDatabase", name, options);
    if (!name.matches("[a-z][a-z0-9-]{0,39}"))
      throw new IllegalArgumentException("Name must be lower case letters, digits and hyphens, but is " + name);
    var child = CustomResourceOptions.builder().parent(this).build();
    var group = new ResourceGroup(name, ResourceGroupArgs.Empty, child);
    // Named, rather than by Pulumi, so that the applications find it in the resource group of the database they are given
    var administrator = new UserAssignedIdentity(name + "-administrator", UserAssignedIdentityArgs.builder()
        .resourceGroupName(group.name())
        .resourceName(ADMINISTRATOR)
        .build(), child);
    // Pulumi adds a random suffix to the name, which must be globally unique, as it is the first label of the host name
    var server = new Server(name, ServerArgs.builder()
        .resourceGroupName(group.name())
        .version("12.0")
        .administrators(ServerExternalAdministratorArgs.builder()
            .administratorType(AdministratorType.ActiveDirectory)
            .azureADOnlyAuthentication(true)
            .login(administrator.name())
            .principalType(PrincipalType.Application)
            .sid(administrator.principalId())
            .tenantId(administrator.tenantId())
            .build())
        .minimalTlsVersion(MinimalTlsVersion._1_2)
        .publicNetworkAccess(args.virtualNetworkId() == null
            ? ServerPublicNetworkAccessFlag.Enabled
            : ServerPublicNetworkAccessFlag.Disabled)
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
    // What the applications reach the database through, which they are given it once there is
    Output<String> access;
    if (args.virtualNetworkId() == null) {
      // The start and end address 0.0.0.0 allows connections from Azure services, like the function apps
      access = new FirewallRule(name + "-azure", FirewallRuleArgs.builder()
          .resourceGroupName(group.name())
          .serverName(server.name())
          .startIpAddress("0.0.0.0")
          .endIpAddress("0.0.0.0")
          .build(), child).id();
    } else {
      var endpoint = new PrivateEndpoint(name, PrivateEndpointArgs.builder()
          .resourceGroupName(group.name())
          .subnet(com.pulumi.azurenative.network.inputs.SubnetArgs.builder()
              .id(args.virtualNetworkId().applyValue(VirtualNetwork::privateEndpointsSubnetId))
              .build())
          .privateLinkServiceConnections(server.id().applyValue(id -> List.of(PrivateLinkServiceConnectionArgs.builder()
              .name(name)
              .privateLinkServiceId(id)
              .groupIds("sqlServer")
              .build())))
          .build(), endpointOptions(this));
      // Registers the address of the endpoint in the network's private DNS zone, under the server's name
      access = new PrivateDnsZoneGroup(name, PrivateDnsZoneGroupArgs.builder()
          .resourceGroupName(group.name())
          .privateEndpointName(endpoint.name())
          .privateDnsZoneConfigs(args.virtualNetworkId().applyValue(id -> List.of(PrivateDnsZoneConfigArgs.builder()
              .name("sql")
              .privateDnsZoneId(VirtualNetwork.sqlDnsZoneId(id))
              .build())))
          .build(), child).id();
    }

    // Known once the applications given it can reach the database
    this.databaseId = Output.tuple(database.id(), access).applyValue(t -> t.t1);
    Output<Optional<String>> virtualNetworkId = args.virtualNetworkId() == null
        ? Output.of(Optional.empty())
        : args.virtualNetworkId().applyValue(Optional::of);
    this.diagram = Output.tuple(group.name(), server.name(), database.name(), databaseId, virtualNetworkId)
        .applyValue(t -> new DiagramModel.Database(name, t.t1, t.t2, t.t3, t.t4, t.t5));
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

  /// The resource id of the identity that is the administrator of the server of the database, see [#ADMINISTRATOR]
  /// The options of the private endpoint, a child of the component. Azure doesn't let an endpoint change its connection,
  /// so it is replaced whenever the server it connects to is, as when its administrator changes.
  static CustomResourceOptions endpointOptions(SqlDatabase parent) {
    return CustomResourceOptions.builder()
        .parent(parent)
        .replaceOnChanges("privateLinkServiceConnections")
        .build();
  }

  static String administratorId(String databaseId) {
    return parse(databaseId).group(1) + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/" + ADMINISTRATOR;
  }

  static String resourceGroup(String databaseId) {
    return parse(databaseId).group(2);
  }

  static String serverName(String databaseId) {
    return parse(databaseId).group(3);
  }

  static String databaseName(String databaseId) {
    return parse(databaseId).group(4);
  }

  private static Matcher parse(String databaseId) {
    Matcher matcher = DATABASE_ID.matcher(databaseId);
    if (!matcher.matches())
      throw new IllegalArgumentException("Not the resource id of an Azure SQL database: " + databaseId);
    return matcher;
  }

}
