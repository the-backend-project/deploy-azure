package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class ContainerImageTest {

  @Test
  public void whenOnlyEntrypointThenItIsTheCommand() {
    ContainerImage image = ContainerImage.parse("app", "sha256:abc\nlinux/amd64\nE /hello-world\n\n");
    assertThat(image).isEqualTo(new ContainerImage("sha256:abc", "linux/amd64", List.of("/hello-world"), List.of()));
    assertThat(image.command()).containsExactly("/hello-world");
  }

  @Test
  public void whenEntrypointAndCmdThenTheCommandIsBoth() {
    assertThat(ContainerImage.parse("app", "sha256:abc\nlinux/amd64\nE /app\nC serve\nC --port\nC 8080\n\n").command())
        .containsExactly("/app", "serve", "--port", "8080");
  }

  @Test
  public void whenRunWithArgumentsThenTheyReplaceCmd() {
    assertThat(ContainerImage.parse("app", "sha256:abc\nlinux/amd64\nE /app\nC serve\n\n").command(List.of("migrate")))
        .containsExactly("/app", "migrate");
  }

  @Test
  public void whenOnlyCmdThenArgumentsReplaceIt() {
    ContainerImage image = ContainerImage.parse("app", "sha256:abc\nlinux/amd64\nC /app\nC serve\n\n");
    assertThat(image.command()).containsExactly("/app", "serve");
    assertThat(image.command(List.of("/app", "migrate"))).containsExactly("/app", "migrate");
  }

  @Test
  public void whenOtherPlatformThenFails() {
    assertThatThrownBy(() -> ContainerImage.parse("app", "sha256:abc\nlinux/arm64\nE /app\n\n"))
        .hasMessageContaining("linux/arm64");
  }

  @Test
  public void whenExtractedDirectoryIsReadOnlyThenItIsDeletedAnyway(@TempDir Path temp) throws Exception {
    Path rootfs = temp.resolve("rootfs");
    Path lib64 = Files.createDirectories(rootfs.resolve("lib64"));
    Files.writeString(lib64.resolve("libm.so.6"), "x");
    Files.createSymbolicLink(rootfs.resolve("lib"), Path.of("lib64"));
    Files.setPosixFilePermissions(lib64, PosixFilePermissions.fromString("r-xr-xr-x"));
    ContainerImage.deleteRecursively(rootfs);
    assertThat(rootfs).doesNotExist();
  }

}
