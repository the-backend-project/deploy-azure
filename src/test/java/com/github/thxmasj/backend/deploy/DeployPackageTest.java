package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// Runs the script of [FunctionsApp#deployPackage(FunctionPackage)] with a fake `az`, which fails as told the first
/// times it is run, and a `sleep` which doesn't wait
public class DeployPackageTest {

  private static final String REFUSED = """
      ERROR: An error occured during deployment. Status Code: 400, Details: {"error":"BlobUploadFailedException: \
      Failed to upload blob to storage account: Response status code does not indicate success: 403 (This request is \
      not authorized to perform this operation using this permission.)."}""";

  @TempDir
  Path dir;

  @Test
  void retriesWhileTheStorageAccountRefusesTheUpload() throws Exception {
    var result = run(List.of(REFUSED, REFUSED));

    assertThat(result.status()).isEqualTo(0);
    assertThat(calls()).isEqualTo(3);
    assertThat(result.output()).contains("deployed");
  }

  @Test
  void failsAtOnceOnAnotherError() throws Exception {
    var result = run(List.of("ERROR: The function app was not found"));

    assertThat(result.status()).isEqualTo(1);
    assertThat(calls()).isEqualTo(1);
    assertThat(result.output()).contains("was not found");
  }

  @Test
  void failsWithTheLastErrorWhenTheRoleNeverApplies() throws Exception {
    var result = run(Collections.nCopies(40, REFUSED));

    assertThat(result.status()).isEqualTo(1);
    assertThat(calls()).isEqualTo(30);
    assertThat(result.output()).contains("BlobUploadFailedException");
  }

  private record Result(int status, String output) {}

  /// Runs the script, with `az` failing with each of the errors in turn, then succeeding
  private Result run(List<String> errors) throws IOException, InterruptedException {
    Path bin = Files.createDirectories(dir.resolve("bin"));
    for (int i = 0; i < errors.size(); i++)
      Files.writeString(dir.resolve("error" + (i + 1)), errors.get(i));
    executable(bin.resolve("az"), """
        #!/bin/sh
        n=$(( $(cat "%1$s/calls" 2>/dev/null || echo 0) + 1 ))
        echo $n > "%1$s/calls"
        [ "$*" = "functionapp deployment source config-zip --resource-group group --name app --src %1$s/app.zip" ] || { echo "unexpected: $*" >&2; exit 2; }
        if [ -f "%1$s/error$n" ]; then cat "%1$s/error$n" >&2; exit 1; fi
        echo deployed
        """.formatted(dir));
    executable(bin.resolve("sleep"), "#!/bin/sh\n");
    var script = FunctionsApp.deployPackage(new FunctionPackage(dir.resolve("app.zip"), "sha256"));
    var builder = new ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true);
    builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    builder.environment().put("RESOURCE_GROUP", "group");
    builder.environment().put("FUNCTION_APP", "app");
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    return new Result(process.waitFor(), output);
  }

  private int calls() throws IOException {
    return Integer.parseInt(Files.readString(dir.resolve("calls")).strip());
  }

  private static void executable(Path file, String content) throws IOException {
    Files.writeString(file, content);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
  }

}
