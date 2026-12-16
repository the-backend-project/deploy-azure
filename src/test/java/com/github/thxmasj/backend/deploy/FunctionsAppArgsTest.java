package com.github.thxmasj.backend.deploy;

import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Alerts.alerts;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Database.database;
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

  @Test
  void everySettingButTheImageAndTheDatabaseHasTheDefaultOfTheStackConfiguration() {
    FunctionsAppArgs args = functionsAppArgs("demo").database(database()).build();

    assertThat(args.image()).isEqualTo("demo");
    assertThat(args.environment().variables()).isEmpty();
    assertThat(args.environment().outputs()).isEmpty();
    assertThat(args.environment().urlVariables()).isEmpty();
    assertThat(args.database()).isEqualTo(new FunctionsAppArgs.Database(
        List.of("migrate"), "App", null, "Norwegian_100_CS_AS_SC_UTF8", 0.5, 1, 60, false, null, null));
    assertThat(args.scale()).isEqualTo(new FunctionsAppArgs.Scale(512, 10));
    assertThat(args.alerts()).isEqualTo(new FunctionsAppArgs.Alerts(List.of(), 15));
    assertThat(args.functions().definitions()).isEmpty();
    assertThat(args.functions().hostExtensions()).isEmpty();
    assertThat(args.workDirectory()).isNull();
  }

  @Test
  void whetherTheApplicationHasADatabaseIsSetExplicitly() {
    assertThatThrownBy(() -> functionsAppArgs("demo").build())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("noDatabase()");
    assertThatThrownBy(() -> functionsAppArgs("demo").database((FunctionsAppArgs.Database) null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void anApplicationWithoutADatabaseHasNone() {
    assertThat(functionsAppArgs("demo").noDatabase().build().database()).isNull();
    assertThat(functionsAppArgs("demo").database(database()).noDatabase().build().database()).isNull();
    assertThat(functionsAppArgs("demo").noDatabase().database(database()).build().database()).isNotNull();
  }

  @Test
  void aGroupKeepsTheDefaultsOfWhatIsntSet() {
    FunctionsAppArgs args = functionsAppArgs("demo")
        .database(database().schema("shop").autoPauseDelay(-1))
        .build();

    assertThat(args.database().schema()).isEqualTo("shop");
    assertThat(args.database().autoPauseDelay()).isEqualTo(-1);
    assertThat(args.database().minCapacity()).isEqualTo(0.5);
    assertThat(args.database().collation()).isEqualTo("Norwegian_100_CS_AS_SC_UTF8");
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
    assertThatThrownBy(() -> database().autoPauseDelay(10).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> database().minCapacity(2).maxCapacity(1).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> alerts().frequency(-1).build())
        .isInstanceOf(IllegalArgumentException.class);
  }

}
