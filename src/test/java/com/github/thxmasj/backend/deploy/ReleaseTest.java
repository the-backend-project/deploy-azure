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
  private final Map<String, String> environment = new HashMap<>();
  private final Map<String, Output<String>> exports = new LinkedHashMap<>();
  private final Map<String, List<String>> tags = new HashMap<>();
  private final List<String> pinned = new ArrayList<>();

  private Release release() {
    return Release.of(key -> Optional.ofNullable(settings.get(key)), environment::get, exports::put);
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
    environment.put("GITHUB_REPOSITORY_OWNER", "The-Backend-Project");
    tags.put("the-backend-project/kibitzer-api", List.of("main", "0.9.0", "0.10.0", "0.10.1", "1.0.0-rc1"));
    // 0.10.1 failed to publish the engine
    tags.put("the-backend-project/kibitzer-engine", List.of("0.9.0", "0.10.0", "main"));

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
    settings.put("registry", "owner");
    tags.put("owner/app", List.of("9.9.9", "10.0.0", "2.10.0"));
    assertThat(resolve(release().image("image", "app")).release()).contains("10.0.0");
  }

  @Test
  void theReleaseSettingIsTheTagWithoutLookingItUp() {
    settings.put("registry", "Owner");
    environment.put("GITHUB_REPOSITORY_OWNER", "other");
    settings.put("release", "0.9.0");

    var images = resolve(release().image("image", "app"));

    assertThat(images.get("image")).isEqualTo("ghcr.io/owner/app@sha256:0.9.0");
  }

  @Test
  void aConfiguredImageIsTakenAsItIsAndLeftOutOfTheRelease() {
    settings.put("registry", "owner");
    settings.put("apiImage", "api-local");
    tags.put("owner/engine", List.of("1.0.0"));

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
  void withoutAnOwnerItFails() {
    settings.put("registry", " ");
    assertThatThrownBy(() -> resolve(release().image("image", "app")))
        .hasMessageContaining("Set registry");
  }

  @Test
  void withoutACommonVersionItFails() {
    settings.put("registry", "owner");
    tags.put("owner/api", List.of("1.0.0", "main"));
    tags.put("owner/engine", List.of("1.1.0"));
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
    settings.put("registry", "owner");
    var images = release().image("image", "app").resolve(null, null);
    assertThat(images.get("image")).isEqualTo("ghcr.io/owner/app:release");
    assertThat(Release.of(key -> Optional.empty(), key -> null, (k, v) -> {}).image("image", "app")
        .resolve(null, null).get("image")).isEqualTo("app:release");
  }

}
