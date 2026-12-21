package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class FunctionPackageTest {

  @TempDir
  Path dir;

  @Test
  void dynamicallyLinkedExecutableRunsWithPackagedLoader() throws IOException {
    Path rootfs = rootfs("demo", "lib64/ld-linux-x86-64.so.2", "lib64/libc.so.6", "lib64/libz.so.1.3");
    FunctionPackage functionPackage = FunctionPackage.build(rootfs, List.of("/demo"), dir.resolve("package.zip"));
    try (FileSystem zip = open(functionPackage.file())) {
      assertThat(Files.readString(zip.getPath(FunctionPackage.LAUNCHER))).endsWith(
          "exec './lib64/ld-linux-x86-64.so.2' --library-path \"$PWD/lib64\" './demo'\n");
      assertThat(Files.readString(zip.getPath("host.json")))
          .contains("\"enableProxyingHttpRequest\": true")
          .contains("\"excludedTypes\": \"Trace\"");
      assertThat(permissions(zip, "demo")).isEqualTo("rwxr-xr-x");
      assertThat(permissions(zip, "lib64/ld-linux-x86-64.so.2")).isEqualTo("rwxr-xr-x");
    }
  }

  @Test
  void staticallyLinkedExecutableRunsDirectlyWithArguments() throws IOException {
    Path rootfs = rootfs("app/server");
    FunctionPackage functionPackage = FunctionPackage.build(
        rootfs,
        List.of("/app/server", "serve", "it's"),
        dir.resolve("package.zip")
    );
    try (FileSystem zip = open(functionPackage.file())) {
      assertThat(Files.readString(zip.getPath(FunctionPackage.LAUNCHER)))
          .endsWith("exec './app/server' 'serve' 'it'\\''s'\n");
    }
  }

  @Test
  void theMigrationPackageRunsTheMigrateAdminProcessFromAPythonFunction() throws IOException {
    Path rootfs = rootfs("demo", "lib64/ld-linux-x86-64.so.2", "lib64/libc.so.6");
    FunctionPackage functionPackage = FunctionPackage.buildMigration(
        rootfs, List.of("/demo", "migrate"), dir.resolve("migrate.zip"));
    try (FileSystem zip = open(functionPackage.file())) {
      String script = Files.readString(zip.getPath(FunctionPackage.MIGRATE));
      assertThat(script)
          .doesNotContain("PORT")
          .endsWith("exec './lib64/ld-linux-x86-64.so.2' --library-path \"$PWD/lib64\" './demo' 'migrate'\n");
      assertThat(Files.readString(zip.getPath(FunctionPackage.MIGRATE_FUNCTION)))
          .contains("@app.route(route=\"migrate\", methods=[\"POST\"])")
          .contains("os.path.join(directory, \"migrate.sh\")")
          .contains("timeout=200")
          .contains("headers={\"X-Exit-Status\": str(status)}")
          .contains("http_auth_level=func.AuthLevel.FUNCTION");
      JsonObject host = json(zip, "host.json");
      assertThat(host.has("customHandler")).isFalse();
      assertThat(host.getAsJsonObject("logging").getAsJsonObject("applicationInsights")
          .getAsJsonObject("samplingSettings").get("excludedTypes").getAsString()).isEqualTo("Trace");
      assertThat(permissions(zip, "demo")).isEqualTo("rwxr-xr-x");
      assertThat(Files.exists(zip.getPath(FunctionPackage.LAUNCHER))).isFalse();
    }
  }

  @Test
  void theProvisioningPackageIsACustomHandlerRequiringAFunctionKey() throws IOException {
    Path rootfs = rootfs("provision-database", "lib64/ld-linux-x86-64.so.2", "lib64/libc.so.6");
    FunctionPackage functionPackage = FunctionPackage.buildProvisioning(
        rootfs, List.of("/provision-database"), dir.resolve("provision.zip"));
    try (FileSystem zip = open(functionPackage.file())) {
      assertThat(Files.readString(zip.getPath(FunctionPackage.LAUNCHER)))
          .contains("export PORT=\"$FUNCTIONS_CUSTOMHANDLER_PORT\"")
          .endsWith("exec './lib64/ld-linux-x86-64.so.2' --library-path \"$PWD/lib64\" './provision-database'\n");
      JsonObject customHandler = json(zip, "host.json").getAsJsonObject("customHandler");
      assertThat(customHandler.get("enableProxyingHttpRequest").getAsBoolean()).isTrue();
      assertThat(customHandler.getAsJsonObject("http").get("defaultAuthorizationLevel").getAsString())
          .isEqualTo("function");
    }
    // The application's package doesn't
    FunctionPackage application = FunctionPackage.build(rootfs, List.of("/provision-database"),
        dir.resolve("package.zip"));
    try (FileSystem zip = open(application.file())) {
      assertThat(json(zip, "host.json").getAsJsonObject("customHandler").getAsJsonObject("http")
          .get("defaultAuthorizationLevel").getAsString()).isEqualTo("anonymous");
    }
  }

  @Test
  void theMigrationPackageMustNotOverwriteAFileOfTheImage() throws IOException {
    Path rootfs = rootfs("demo", "function_app.py");
    assertThatThrownBy(() -> FunctionPackage.buildMigration(rootfs, List.of("/demo", "migrate"),
        dir.resolve("migrate.zip")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("function_app.py");
  }

  @Test
  void packageIsReproducible() throws IOException, InterruptedException {
    Path rootfs = rootfs("demo", "lib64/libc.so.6");
    FunctionPackage first = FunctionPackage.build(rootfs, List.of("/demo"), dir.resolve("first.zip"));
    // Zip timestamps have a resolution of a second, so a time leaking into the package shows only across seconds
    Thread.sleep(1100);
    Files.setLastModifiedTime(rootfs.resolve("demo"), FileTime.from(Instant.now().plusSeconds(60)));
    FunctionPackage second = FunctionPackage.build(rootfs, List.of("/demo"), dir.resolve("second.zip"));
    assertThat(second.sha256()).isEqualTo(first.sha256());
    assertThat(Files.readAllBytes(second.file())).isEqualTo(Files.readAllBytes(first.file()));
  }

  @Test
  void withoutKafkaTriggersTheHostHasNoExtensions() throws IOException {
    Path rootfs = rootfs("demo");
    FunctionPackage functionPackage = FunctionPackage.build(rootfs, List.of("/demo"), dir.resolve("package.zip"));
    try (FileSystem zip = open(functionPackage.file())) {
      JsonObject host = json(zip, "host.json");
      assertThat(host.has("extensionBundle")).isFalse();
      assertThat(host.getAsJsonObject("extensions").keySet()).containsExactly("http");
      assertThat(host.getAsJsonObject("customHandler").get("enableProxyingHttpRequest").getAsBoolean()).isTrue();
    }
  }

  @Test
  void otherFunctionsAreAddedWithTheSettingsOfTheirExtensions() throws IOException {
    Path rootfs = rootfs("demo");
    String functionJson = """
        {
          "bindings": [{"type": "queueTrigger", "direction": "in", "name": "message", "queueName": "orders"}]
        }
        """;
    FunctionPackage functionPackage = FunctionPackage.build(
        rootfs,
        List.of("/demo"),
        List.of(new FunctionDefinition("orders", functionJson), new FunctionDefinition("refunds", functionJson)),
        Map.of("queues", "{\n  \"batchSize\": 1\n}", "kafka", "{\"maxRetries\": -1}"),
        dir.resolve("package.zip")
    );
    try (FileSystem zip = open(functionPackage.file())) {
      assertThat(Files.readString(zip.getPath("orders/function.json"))).isEqualTo(functionJson);
      assertThat(Files.readString(zip.getPath("refunds/function.json"))).isEqualTo(functionJson);
      JsonObject host = json(zip, "host.json");
      assertThat(host.getAsJsonObject("extensionBundle").get("id").getAsString())
          .isEqualTo("Microsoft.Azure.Functions.ExtensionBundle");
      assertThat(host.getAsJsonObject("extensionBundle").get("version").getAsString()).isEqualTo("[4.0.0, 5.0.0)");
      JsonObject extensions = host.getAsJsonObject("extensions");
      assertThat(extensions.keySet()).containsExactly("http", "kafka", "queues");
      assertThat(extensions.getAsJsonObject("queues").get("batchSize").getAsInt()).isEqualTo(1);
      assertThat(extensions.getAsJsonObject("kafka").get("maxRetries").getAsInt()).isEqualTo(-1);
      assertThat(extensions.getAsJsonObject("http").get("routePrefix").getAsString()).isEmpty();
      assertThat(host.getAsJsonObject("customHandler").get("enableProxyingHttpRequest").getAsBoolean()).isTrue();
    }
  }

  @Test
  void aFunctionMustNotBeNamedAfterAFileOfTheImage() throws IOException {
    Path rootfs = rootfs("demo", "orders/data");
    assertThatThrownBy(() -> FunctionPackage.build(rootfs, List.of("/demo"),
        List.of(new FunctionDefinition("orders", "{}")), Map.of(), dir.resolve("package.zip")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("orders");
  }

  @Test
  void functionsMustHaveNamesOfTheirOwn() throws IOException {
    Path rootfs = rootfs("demo");
    assertThatThrownBy(() -> FunctionPackage.build(rootfs, List.of("/demo"),
        List.of(new FunctionDefinition("orders", "{}"), new FunctionDefinition("Orders", "{}")), Map.of(),
        dir.resolve("package.zip")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theHttpExtensionIsTheDeployments() throws IOException {
    Path rootfs = rootfs("demo");
    assertThatThrownBy(() -> FunctionPackage.build(rootfs, List.of("/demo"), List.of(),
        Map.of("http", "{}"), dir.resolve("package.zip")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void entryPointMustBeAbsolute() throws IOException {
    Path rootfs = rootfs("demo");
    assertThatThrownBy(() -> FunctionPackage.build(rootfs, List.of("demo"), dir.resolve("package.zip")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private Path rootfs(String... files) throws IOException {
    Path rootfs = dir.resolve("rootfs");
    for (String file : files) {
      Path path = rootfs.resolve(file);
      Files.createDirectories(path.getParent());
      Files.writeString(path, file);
      Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
    }
    return rootfs;
  }

  private static String permissions(FileSystem zip, String path) throws IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(zip.getPath(path)));
  }

  private static JsonObject json(FileSystem zip, String path) throws IOException {
    return JsonParser.parseString(Files.readString(zip.getPath(path))).getAsJsonObject();
  }

  private static FileSystem open(Path zip) throws IOException {
    return FileSystems.newFileSystem(URI.create("jar:" + zip.toUri()), Map.of("enablePosixFileAttributes", "true"));
  }

}
