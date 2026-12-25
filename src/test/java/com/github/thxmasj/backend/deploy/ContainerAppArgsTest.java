package com.github.thxmasj.backend.deploy;

import static com.github.thxmasj.backend.deploy.ContainerAppArgs.Scale.scale;
import static com.github.thxmasj.backend.deploy.ContainerAppArgs.containerAppArgs;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

public class ContainerAppArgsTest {

  @Test
  void everySettingButTheImageHasADefault() {
    ContainerAppArgs args = containerAppArgs("ghcr.io/example/engine:1.0").build();
    assertThat(args.scale()).isEqualTo(new ContainerAppArgs.Scale(0.5, 10));
    assertThat(args.alerts().frequency()).isEqualTo(15);
    assertThat(args.environment().variables()).isEmpty();
    assertThat(args.location()).isNull();
    assertThat(args.registryCredentials()).isNull();
  }

  @Test
  void eachVcpuHasTwoGibOfMemory() {
    assertThat(scale().cpu(0.25).build().memory()).isEqualTo("0.5Gi");
    assertThat(scale().cpu(0.5).build().memory()).isEqualTo("1Gi");
    assertThat(scale().cpu(0.75).build().memory()).isEqualTo("1.5Gi");
    assertThat(scale().cpu(4).build().memory()).isEqualTo("8Gi");
  }

  @Test
  void theVcpusAreAQuarterToFourInStepsOfAQuarter() {
    assertThatThrownBy(() -> scale().cpu(0.1).build()).hasMessageContaining("0.25 to 4");
    assertThatThrownBy(() -> scale().cpu(4.25).build()).hasMessageContaining("0.25 to 4");
    assertThatThrownBy(() -> scale().cpu(1.3).build()).hasMessageContaining("steps of 0.25");
  }

  @Test
  void theMaximumReplicaCountIsOneToAThousand() {
    assertThatThrownBy(() -> scale().maximumReplicaCount(0).build()).hasMessageContaining("1 to 1000");
    assertThatThrownBy(() -> scale().maximumReplicaCount(1001).build()).hasMessageContaining("1 to 1000");
  }

}
