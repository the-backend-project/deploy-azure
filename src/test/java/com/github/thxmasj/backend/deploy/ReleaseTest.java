package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pulumi.core.Output;
import com.pulumi.test.PulumiTest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

public class ReleaseTest {

  private final Map<String, String> settings = new HashMap<>();
  private final Map<String, Output<String>> exports = new LinkedHashMap<>();
  private final Map<String, List<String>> tags = new HashMap<>();
  private final List<String> pinned = new ArrayList<>();

  private Release release() {
    return Release.of(key -> Optional.ofNullable(settings.get(key)), exports::put);
  }

  private Release.Images resolve(Release release) {
    return release.resolve(this::tags, reference -> {
      pinned.add(reference);
      return reference.replaceFirst(":[^:/]+$", "") + "@sha256:" + reference.substring(reference.lastIndexOf(':') + 1);
    });
  }

  private List<String> tags(String repository) {
    List<String> list = tags.get(repository);
    if (list == null)
      throw new AssertionError("Looked up " + repository);
    return list;
  }

  private Map<String, String> exported() {
    Map<String, String> values = new LinkedHashMap<>();
    exports.forEach((key, value) -> values.put(key, PulumiTest.extractValue(value)));
    return values;
  }

  @Test
  void theLatestReleaseIsTheHighestVersionThatEveryPackageHas() {
    settings.put("registry", "ghcr.io/the-backend-project");
    tags.put("ghcr.io/the-backend-project/kibitzer-api", List.of("main", "0.9.0", "0.10.0", "0.10.1", "1.0.0-rc1"));
    // 0.10.1 failed to publish the engine
    tags.put("ghcr.io/the-backend-project/kibitzer-engine", List.of("0.9.0", "0.10.0", "main"));

    var images = resolve(release().image("apiImage", "kibitzer-api").image("engineImage", "kibitzer-engine"));

    assertThat(images.release()).contains("0.10.0");
    assertThat(images.get("apiImage")).isEqualTo("ghcr.io/the-backend-project/kibitzer-api@sha256:0.10.0");
    assertThat(images.get("engineImage")).isEqualTo("ghcr.io/the-backend-project/kibitzer-engine@sha256:0.10.0");
    assertThat(pinned).containsExactly("ghcr.io/the-backend-project/kibitzer-api:0.10.0",
        "ghcr.io/the-backend-project/kibitzer-engine:0.10.0");
    assertThat(exported()).containsExactly(
        Map.entry("release", "0.10.0"),
        Map.entry("apiImage", "ghcr.io/the-backend-project/kibitzer-api@sha256:0.10.0"),
        Map.entry("engineImage", "ghcr.io/the-backend-project/kibitzer-engine@sha256:0.10.0"));
  }

  @Test
  void versionsAreComparedByNumber() {
    settings.put("registry", "docker.io/owner");
    tags.put("docker.io/owner/app", List.of("9.9.9", "10.0.0", "2.10.0"));
    assertThat(resolve(release().image("image", "app")).release()).contains("10.0.0");
  }

  @Test
  void theReleaseSettingIsTheTagWithoutLookingItUp() {
    settings.put("registry", "example.azurecr.io/");
    settings.put("release", "0.9.0");

    var images = resolve(release().image("image", "app"));

    assertThat(images.get("image")).isEqualTo("example.azurecr.io/app@sha256:0.9.0");
  }

  @Test
  void aConfiguredImageIsTakenAsItIsAndLeftOutOfTheRelease() {
    settings.put("registry", "ghcr.io/owner");
    settings.put("apiImage", "api-local");
    tags.put("ghcr.io/owner/engine", List.of("1.0.0"));

    var images = resolve(release().image("apiImage", "api").image("engineImage", "engine"));

    assertThat(images.get("apiImage")).isEqualTo("api-local");
    assertThat(images.get("engineImage")).isEqualTo("ghcr.io/owner/engine@sha256:1.0.0");
    assertThat(pinned).containsExactly("ghcr.io/owner/engine:1.0.0");
    assertThat(exported()).containsKeys("release", "apiImage", "engineImage");
  }

  @Test
  void withEveryImageConfiguredThereIsNoRelease() {
    settings.put("image", "app");
    settings.put("release", "");

    var images = resolve(release().image("image", "app"));

    assertThat(images.release()).isEmpty();
    assertThat(images.get("image")).isEqualTo("app");
    assertThat(pinned).isEmpty();
    assertThat(exported()).containsExactly(Map.entry("image", "app"));
  }

  @Test
  void withoutARegistryItFails() {
    settings.put("registry", " ");
    assertThatThrownBy(() -> resolve(release().image("image", "app")))
        .hasMessageContaining("Set registry");
  }

  @Test
  void theRegistryBeginsWithItsHost() {
    settings.put("registry", "the-backend-project");
    assertThatThrownBy(() -> resolve(release().image("image", "app")))
        .hasMessageContaining("registry must begin with the host of the registry, such as"
            + " ghcr.io/the-backend-project");
  }

  @Test
  void theRegistryIsGivenWithoutAScheme() {
    settings.put("registry", "https://example.azurecr.io");
    assertThatThrownBy(() -> resolve(release().image("image", "app")))
        .hasMessageContaining("registry is given without a scheme, as in example.azurecr.io");
  }

  @Test
  void theRegistryIsInLowerCase() {
    settings.put("registry", "GHCR.io/Example-Org");
    tags.put("ghcr.io/example-org/app", List.of("1.0.0"));
    assertThat(resolve(release().image("image", "app")).get("image"))
        .isEqualTo("ghcr.io/example-org/app@sha256:1.0.0");
  }

  @Test
  void aRegistryOnAPortOrLocalhostHasAHost() {
    settings.put("registry", "registry.example.com:5000/team");
    tags.put("registry.example.com:5000/team/app", List.of("1.0.0"));
    assertThat(resolve(release().image("image", "app")).get("image"))
        .isEqualTo("registry.example.com:5000/team/app@sha256:1.0.0");
    settings.put("registry", "localhost:5000");
    tags.put("localhost:5000/app", List.of("2.0.0"));
    assertThat(resolve(release().image("image", "app")).get("image")).isEqualTo("localhost:5000/app@sha256:2.0.0");
  }

  @Test
  void withoutACommonVersionItFails() {
    settings.put("registry", "ghcr.io/owner");
    tags.put("ghcr.io/owner/api", List.of("1.0.0", "main"));
    tags.put("ghcr.io/owner/engine", List.of("1.1.0"));
    assertThatThrownBy(() -> resolve(release().image("apiImage", "api").image("engineImage", "engine")))
        .hasMessageContaining("No release has all of [ghcr.io/owner/api, ghcr.io/owner/engine]");
  }

  @Test
  void anImageIsAddedOnce() {
    assertThatThrownBy(() -> release().image("image", "a").image("image", "b"))
        .hasMessageContaining("added twice");
  }

  @Test
  void anImageNotAddedFails() {
    settings.put("image", "app");
    assertThatThrownBy(() -> resolve(release().image("image", "app")).get("other"))
        .hasMessageContaining("No image other");
  }

  @Test
  void theDiagramShowsThePackageWithoutLookups() {
    settings.put("registry", "ghcr.io/owner");
    var images = release().image("image", "app").resolve(null, null);
    assertThat(images.get("image")).isEqualTo("ghcr.io/owner/app:release");
    assertThat(Release.of(key -> Optional.empty(), (k, v) -> {}).image("image", "app")
        .resolve(null, null).get("image")).isEqualTo("app:release");
  }

}
