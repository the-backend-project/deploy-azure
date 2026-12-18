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
  private static final Output<String> REGISTRY_ID = Output.of(
      "/subscriptions/s/resourceGroups/shared/providers/Microsoft.ContainerRegistry/registries/sharedregistry");

  private static FunctionsAppArgs.Database.Builder database(String schema) {
    return FunctionsAppArgs.Database.database(schema, DATABASE_ID, REGISTRY_ID);
  }

  @Test
  void aGivenDatabaseHasTheDefaultsOfTheStackConfiguration() {
    FunctionsAppArgs args = functionsAppArgs("demo").database(database("demo")).build();

    assertThat(args.image()).isEqualTo("demo");
    assertThat(args.environment().variables()).isEmpty();
    assertThat(args.environment().outputs()).isEmpty();
    assertThat(args.environment().urlVariables()).isEmpty();
    assertThat(args.database()).isEqualTo(new FunctionsAppArgs.Database(
        "demo", DATABASE_ID, REGISTRY_ID, List.of("migrate"), "App", null));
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
        .database(database("shop").role("Shop"))
        .build();

    assertThat(args.database().schema()).isEqualTo("shop");
    assertThat(args.database().role()).isEqualTo("Shop");
    assertThat(args.database().migrateArgs()).containsExactly("migrate");
  }

  @Test
  void anApplicationWithADatabaseHasASchemaOfItsOwn() {
    assertThatThrownBy(() -> database(null).build()).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> database(" ").build()).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> database("dbo").build()).isInstanceOf(IllegalArgumentException.class);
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
