package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

public class VirtualNetworkTest {

  private static final String ID =
      "/subscriptions/0000/resourceGroups/shared-network1234/providers/Microsoft.Network/virtualNetworks/shared-networkabcd";

  @Test
  void theSubnetsAndTheDnsZoneAreFoundFromTheResourceIdOfTheNetwork() {
    assertThat(VirtualNetwork.functionsSubnetId(ID)).isEqualTo(ID + "/subnets/functions");
    assertThat(VirtualNetwork.privateEndpointsSubnetId(ID)).isEqualTo(ID + "/subnets/private-endpoints");
    assertThat(VirtualNetwork.sqlDnsZoneId(ID)).isEqualTo("/subscriptions/0000/resourceGroups/shared-network1234"
        + "/providers/Microsoft.Network/privateDnsZones/privatelink.database.windows.net");
    assertThat(VirtualNetwork.resourceGroup(ID)).isEqualTo("shared-network1234");
    assertThat(VirtualNetwork.networkName(ID)).isEqualTo("shared-networkabcd");
  }

  @Test
  void anotherResourceIdIsRefused() {
    assertThatThrownBy(() -> VirtualNetwork.functionsSubnetId(ID + "/subnets/functions"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> VirtualNetwork.functionsSubnetId(
        "/subscriptions/0000/resourceGroups/shared-db1234/providers/Microsoft.Sql/servers/shared-dbabcd"))
        .isInstanceOf(IllegalArgumentException.class);
  }

}
