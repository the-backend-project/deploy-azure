package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

public class FunctionsAppArgsTest {

  @Test
  void everySettingButTheImageHasTheDefaultOfTheStackConfiguration() {
    FunctionsAppArgs args = FunctionsAppArgs.builder("demo").build();

    assertThat(args.image()).isEqualTo("demo");
    assertThat(args.migrateArgs()).containsExactly("migrate");
    assertThat(args.environment().variables()).isEmpty();
    assertThat(args.environment().urlVariables()).isEmpty();
    assertThat(args.database()).isEqualTo(new FunctionsAppArgs.Database(
        "App", null, "Norwegian_100_CS_AS_SC_UTF8", 0.5, 1, 60, false, null, null));
    assertThat(args.scale()).isEqualTo(new FunctionsAppArgs.Scale(512, 10));
    assertThat(args.alerts()).isEqualTo(new FunctionsAppArgs.Alerts(List.of(), 15));
    assertThat(args.functions().definitions()).isEmpty();
    assertThat(args.functions().hostExtensions()).isEmpty();
    assertThat(args.workDirectory()).isNull();
  }

  @Test
  void aGroupKeepsTheDefaultsOfWhatIsntSet() {
    FunctionsAppArgs args = FunctionsAppArgs.builder("demo")
        .database(FunctionsAppArgs.Database.builder().schema("shop").autoPauseDelay(-1).build())
        .build();

    assertThat(args.database().schema()).isEqualTo("shop");
    assertThat(args.database().autoPauseDelay()).isEqualTo(-1);
    assertThat(args.database().minCapacity()).isEqualTo(0.5);
    assertThat(args.database().collation()).isEqualTo("Norwegian_100_CS_AS_SC_UTF8");
  }

  @Test
  void valuesAzureDoesntTakeAreRefusedBeforeDeploying() {
    assertThatThrownBy(() -> FunctionsAppArgs.Scale.builder().instanceMemory(1024).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> FunctionsAppArgs.Scale.builder().maximumInstanceCount(0).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> FunctionsAppArgs.Database.builder().autoPauseDelay(10).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> FunctionsAppArgs.Database.builder().minCapacity(2).maxCapacity(1).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> FunctionsAppArgs.Alerts.builder().frequency(-1).build())
        .isInstanceOf(IllegalArgumentException.class);
  }

}
