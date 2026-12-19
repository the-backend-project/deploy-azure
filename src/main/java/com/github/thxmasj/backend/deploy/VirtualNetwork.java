package com.github.thxmasj.backend.deploy;

import com.pulumi.azurenative.network.VirtualNetworkArgs;
import com.pulumi.azurenative.network.inputs.AddressSpaceArgs;
import com.pulumi.azurenative.network.inputs.DelegationArgs;
import com.pulumi.azurenative.network.inputs.SubnetArgs;
import com.pulumi.azurenative.privatedns.PrivateZone;
import com.pulumi.azurenative.privatedns.PrivateZoneArgs;
import com.pulumi.azurenative.privatedns.VirtualNetworkLink;
import com.pulumi.azurenative.privatedns.VirtualNetworkLinkArgs;
import com.pulumi.azurenative.privatedns.inputs.SubResourceArgs;
import com.pulumi.azurenative.resources.ResourceGroup;
import com.pulumi.azurenative.resources.ResourceGroupArgs;
import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// A virtual network, which the function apps of one or more applications, deployed as a [FunctionsApp] each, send
/// their outbound traffic through, and which a [SqlDatabase] given it is reached in, at a private endpoint. It is in a
/// resource group of its own, so that the applications may be deployed and destroyed independently of it, and it is
/// given to them by its resource id, also in another stack, as a database is. It has:
///
/// - **A subnet for the function apps**, [#FUNCTIONS_SUBNET], delegated to `Microsoft.App/environments`, as the
///   [virtual network integration](https://learn.microsoft.com/azure/azure-functions/flex-consumption-plan) of the
///   Flex Consumption plan requires. The function apps of every application share it, those of the migrate admin
///   processes too. A function app on Flex Consumption sends all its outbound traffic through it, and keeps reaching
///   the internet, as a delegated subnet keeps the outbound access of its service.
/// - **A subnet for private endpoints**, [#PRIVATE_ENDPOINTS_SUBNET], such as that of an SQL server.
/// - **A private DNS zone**, [#SQL_DNS_ZONE], linked to the network, which resolves the host names of the SQL servers
///   with a private endpoint to their private addresses in the network, and only there.
///
/// The network costs nothing, and the private DNS zone a fixed monthly price, see the README.
public final class VirtualNetwork extends ComponentResource {

  /// The name of the subnet of the function apps
  static final String FUNCTIONS_SUBNET = "functions";
  /// The name of the subnet of the private endpoints
  static final String PRIVATE_ENDPOINTS_SUBNET = "private-endpoints";
  /// The private DNS zone of the private endpoints of SQL servers
  static final String SQL_DNS_ZONE = "privatelink.database.windows.net";
  /// The address space of the network, which is private to it, so every network may have the same
  static final String ADDRESS_SPACE = "10.0.0.0/16";
  /// The addresses of the function apps, a thousand, as each instance of a function app on Flex Consumption takes one
  static final String FUNCTIONS_ADDRESSES = "10.0.0.0/22";
  static final String PRIVATE_ENDPOINTS_ADDRESSES = "10.0.4.0/24";

  private static final Pattern NETWORK_ID = Pattern.compile(
      "(/subscriptions/[^/]+/resourceGroups/([^/]+))/providers/Microsoft\\.Network/virtualNetworks/([^/]+)",
      Pattern.CASE_INSENSITIVE);

  private final Output<String> virtualNetworkId;
  private final Output<DiagramModel.Network> diagram;

  /// @param name the name the resources are named after: lower case letters, digits and hyphens, starting with a
  ///     letter, at most 40
  public VirtualNetwork(String name, ComponentResourceOptions options) {
    super("tits:azure:VirtualNetwork", name, options);
    if (!name.matches("[a-z][a-z0-9-]{0,39}"))
      throw new IllegalArgumentException("Name must be lower case letters, digits and hyphens, but is " + name);

    var child = CustomResourceOptions.builder().parent(this).build();
    var group = new ResourceGroup(name, ResourceGroupArgs.Empty, child);
    // The subnets are given with the network, rather than as resources of their own, which an update of the network
    // would remove
    var network = new com.pulumi.azurenative.network.VirtualNetwork(name, VirtualNetworkArgs.builder()
        .resourceGroupName(group.name())
        .addressSpace(AddressSpaceArgs.builder().addressPrefixes(ADDRESS_SPACE).build())
        .subnets(
            SubnetArgs.builder()
                .name(FUNCTIONS_SUBNET)
                .addressPrefix(FUNCTIONS_ADDRESSES)
                .delegations(DelegationArgs.builder()
                    .name("flex-consumption")
                    .serviceName("Microsoft.App/environments")
                    .build())
                .build(),
            SubnetArgs.builder()
                .name(PRIVATE_ENDPOINTS_SUBNET)
                .addressPrefix(PRIVATE_ENDPOINTS_ADDRESSES)
                .build())
        .build(), child);
    var zone = new PrivateZone(name + "-sql", PrivateZoneArgs.builder()
        .resourceGroupName(group.name())
        .privateZoneName(SQL_DNS_ZONE)
        .location("global")
        .build(), child);
    var link = new VirtualNetworkLink(name + "-sql", VirtualNetworkLinkArgs.builder()
        .resourceGroupName(group.name())
        .privateZoneName(zone.name())
        .virtualNetwork(SubResourceArgs.builder().id(network.id()).build())
        .registrationEnabled(false)
        .location("global")
        .build(), child);

    // Known once the zone resolves in the network, so that the private endpoints given it are found there
    this.virtualNetworkId = Output.tuple(network.id(), link.id()).applyValue(t -> t.t1);
    this.diagram = Output.tuple(group.name(), network.name(), virtualNetworkId).applyValue(t ->
        new DiagramModel.Network(name, t.t1, t.t2, t.t3));
    registerOutputs(Map.of("virtualNetworkId", virtualNetworkId));
  }

  /// The resource id of the network, which [FunctionsAppArgs.Builder#virtualNetworkId(Output)] and
  /// [SqlDatabaseArgs.Builder#virtualNetworkId(Output)] take, also in a stack of its own
  public Output<String> virtualNetworkId() {
    return virtualNetworkId;
  }

  /// What [DeploymentDiagram] draws of it
  Output<DiagramModel.Network> diagram() {
    return diagram;
  }

  /// The resource id of the subnet of the function apps of the network
  static String functionsSubnetId(String virtualNetworkId) {
    return parse(virtualNetworkId).group(0) + "/subnets/" + FUNCTIONS_SUBNET;
  }

  /// The resource id of the subnet of the private endpoints of the network
  static String privateEndpointsSubnetId(String virtualNetworkId) {
    return parse(virtualNetworkId).group(0) + "/subnets/" + PRIVATE_ENDPOINTS_SUBNET;
  }

  /// The resource id of the private DNS zone of the SQL servers, which is in the resource group of the network
  static String sqlDnsZoneId(String virtualNetworkId) {
    return parse(virtualNetworkId).group(1) + "/providers/Microsoft.Network/privateDnsZones/" + SQL_DNS_ZONE;
  }

  static String resourceGroup(String virtualNetworkId) {
    return parse(virtualNetworkId).group(2);
  }

  static String networkName(String virtualNetworkId) {
    return parse(virtualNetworkId).group(3);
  }

  /// The address ranges of the subnets, by their names, as the diagram shows them
  static List<Map.Entry<String, String>> subnets() {
    return List.of(Map.entry(FUNCTIONS_SUBNET, FUNCTIONS_ADDRESSES),
        Map.entry(PRIVATE_ENDPOINTS_SUBNET, PRIVATE_ENDPOINTS_ADDRESSES));
  }

  private static Matcher parse(String virtualNetworkId) {
    Matcher matcher = NETWORK_ID.matcher(virtualNetworkId);
    if (!matcher.matches())
      throw new IllegalArgumentException("Not the resource id of a virtual network: " + virtualNetworkId);
    return matcher;
  }

}
