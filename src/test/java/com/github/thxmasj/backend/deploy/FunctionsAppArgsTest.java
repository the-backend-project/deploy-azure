package com.github.thxmasj.backend.deploy;

import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Alerts.alerts;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Environment.environment;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Scale.scale;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.functionsAppArgs;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pulumi.core.Output;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

public class FunctionsAppArgsTest {

  private static final Output<String> DATABASE_ID = Output.of(
      "/subscriptions/s/resourceGroups/shared/providers/Microsoft.Sql/servers/shared-db/databases/shared-db");

  private static FunctionsAppArgs.Database.Builder database(String schema) {
    return database(schema, "Demo");
  }

  private static FunctionsAppArgs.Database.Builder database(String schema, String role) {
    return FunctionsAppArgs.Database.database(schema, role, DATABASE_ID);
  }

  @Test
  void aGivenDatabaseHasTheDefaultsOfTheStackConfiguration() {
    FunctionsAppArgs args = functionsAppArgs("demo").database(database("demo")).build();

    assertThat(args.image()).isEqualTo("demo");
    assertThat(args.environment().variables()).isEmpty();
    assertThat(args.environment().outputs()).isEmpty();
    assertThat(args.environment().urlVariables()).isEmpty();
    assertThat(args.database()).isEqualTo(new FunctionsAppArgs.Database(
        "demo", "Demo", DATABASE_ID, List.of("migrate"), null, FunctionsAppArgs.Database.PROVISION_IMAGE));
    assertThat(args.scale()).isEqualTo(new FunctionsAppArgs.Scale(512, 10));
    assertThat(args.alerts()).isEqualTo(new FunctionsAppArgs.Alerts(List.of(), 15));
    assertThat(args.functions().definitions()).isEmpty();
    assertThat(args.functions().hostExtensions()).isEmpty();
    assertThat(args.workDirectory()).isNull();
  }

  @Test
  void anApplicationHasNoDatabaseUnlessOneIsGiven() {
    assertThat(functionsAppArgs("demo").build().database()).isNull();
    assertThat(functionsAppArgs("demo").database(database("demo")).build().database()).isNotNull();
    assertThatThrownBy(() -> functionsAppArgs("demo").database((FunctionsAppArgs.Database) null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void aGroupKeepsTheDefaultsOfWhatIsntSet() {
    FunctionsAppArgs args = functionsAppArgs("demo")
        .database(database("shop", "Shop").deployerIp("192.0.2.1"))
        .build();

    assertThat(args.database().schema()).isEqualTo("shop");
    assertThat(args.database().role()).isEqualTo("Shop");
    assertThat(args.database().deployerIp()).isEqualTo("192.0.2.1");
    assertThat(args.database().migrateArgs()).containsExactly("migrate");
    assertThat(args.database().provisionImage()).isEqualTo(FunctionsAppArgs.Database.PROVISION_IMAGE);
  }

  @Test
  void theProvisionImageIsTheOnePublishedWithThisVersionUnlessGiven() {
    // The build writes the one last published from main, which a release replaces with its own
    assertThat(FunctionsAppArgs.Database.PROVISION_IMAGE).startsWith("ghcr.io/the-backend-project/deploy-azure-provision");
    assertThat(database("shop").provisionImage("deploy-azure-provision").build().provisionImage())
        .isEqualTo("deploy-azure-provision");
    assertThatThrownBy(() -> database("shop").provisionImage(null).build()).isInstanceOf(NullPointerException.class);
  }

  @Test
  void anApplicationWithADatabaseHasASchemaOfItsOwn() {
    assertThatThrownBy(() -> database(null).build()).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> database(" ").build()).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> database("dbo").build()).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void anApplicationWithADatabaseHasARoleOfItsOwn() {
    assertThatThrownBy(() -> database("demo", null).build()).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> database("demo", " ").build()).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> database("demo", "public").build()).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> database("demo", "db_owner").build()).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void anEnvironmentVariableFromAnOutputIsntAlsoAPlainOneOrTheUrl() {
    assertThatThrownBy(() -> environment()
        .variables(Map.of("ISSUER", "https://example.com"))
        .outputs(Map.of("ISSUER", Output.of("https://example.org")))
        .build())
        .hasMessage("The environment variable ISSUER is set twice");
    assertThatThrownBy(() -> environment()
        .outputs(Map.of("ISSUER", Output.of("https://example.org")))
        .urlVariables(List.of("ISSUER"))
        .build())
        .hasMessage("The environment variable ISSUER is set twice");
  }

  @Test
  void valuesAzureDoesntTakeAreRefusedBeforeDeploying() {
    assertThatThrownBy(() -> scale().instanceMemory(1024).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> scale().maximumInstanceCount(0).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> alerts().frequency(-1).build())
        .isInstanceOf(IllegalArgumentException.class);
  }

}
