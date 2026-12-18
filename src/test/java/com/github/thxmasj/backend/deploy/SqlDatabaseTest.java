package com.github.thxmasj.backend.deploy;

import static com.github.thxmasj.backend.deploy.SqlDatabaseArgs.FreeLimitExhaustionBehavior.AUTO_PAUSE;
import static com.github.thxmasj.backend.deploy.SqlDatabaseArgs.FreeLimitExhaustionBehavior.BILL_OVER_USAGE;
import static com.github.thxmasj.backend.deploy.SqlDatabaseArgs.sqlDatabaseArgs;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

public class SqlDatabaseTest {

  @Test
  void theDefaultsAreThoseOfTheStackConfiguration() {
    assertThat(sqlDatabaseArgs().build())
        .isEqualTo(new SqlDatabaseArgs("Norwegian_100_CS_AS_SC_UTF8", 0.5, 1, 0, false, AUTO_PAUSE, 0, null));
  }

  @Test
  void valuesAzureDoesntTakeAreRefusedBeforeDeploying() {
    assertThatThrownBy(() -> sqlDatabaseArgs().autoPauseDelay(10).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> sqlDatabaseArgs().minCapacity(2).maxCapacity(1).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> sqlDatabaseArgs().maxSize(-1).build())
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aFreeDatabaseTakesAzuresAutoPauseDelayOnly() {
    assertThat(sqlDatabaseArgs().useFreeLimit(true).freeLimitExhaustionBehavior(BILL_OVER_USAGE).build().autoPauseDelay())
        .isZero();
    assertThatThrownBy(() -> sqlDatabaseArgs().useFreeLimit(true).autoPauseDelay(60).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> sqlDatabaseArgs().useFreeLimit(true).autoPauseDelay(-1).build())
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theFreeLimitExhaustionBehaviorIsThatOfAFreeDatabaseOnly() {
    assertThatThrownBy(() -> sqlDatabaseArgs().freeLimitExhaustionBehavior(BILL_OVER_USAGE).build())
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theServerAndDatabaseAreFoundFromTheResourceIdOfTheDatabase() {
    String id = "/subscriptions/0000/resourceGroups/shared-db1234/providers/Microsoft.Sql/servers/shared-dbabcd/databases/shared-dbefgh";

    assertThat(SqlDatabase.resourceGroup(id)).isEqualTo("shared-db1234");
    assertThat(SqlDatabase.serverName(id)).isEqualTo("shared-dbabcd");
    assertThat(SqlDatabase.databaseName(id)).isEqualTo("shared-dbefgh");
    assertThatThrownBy(() -> SqlDatabase.serverName(
        "/subscriptions/0000/resourceGroups/shared-db1234/providers/Microsoft.Sql/servers/shared-dbabcd"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theRegistryIsFoundFromItsResourceId() {
    String id = "/subscriptions/0000/resourceGroups/shared-registry1234/providers/Microsoft.ContainerRegistry/registries/sharedregistryabcd";

    assertThat(ContainerRegistry.resourceGroup(id)).isEqualTo("shared-registry1234");
    assertThat(ContainerRegistry.registryName(id)).isEqualTo("sharedregistryabcd");
    assertThatThrownBy(() -> ContainerRegistry.registryName(id + "/replications/x"))
        .isInstanceOf(IllegalArgumentException.class);
  }

}
