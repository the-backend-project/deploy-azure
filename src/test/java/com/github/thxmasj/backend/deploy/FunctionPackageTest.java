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
  void kafkaTriggersAreFunctionsConsumingFromEventHubs() throws IOException {
    Path rootfs = rootfs("demo");
    FunctionPackage functionPackage = FunctionPackage.build(
        rootfs,
        List.of("/demo"),
        List.of(new KafkaTrigger("orders", "shop.orders", "shop"), new KafkaTrigger("payments", "payments", "shop")),
        dir.resolve("package.zip")
    );
    try (FileSystem zip = open(functionPackage.file())) {
      JsonObject function = json(zip, "orders/function.json");
      JsonObject binding = function.getAsJsonArray("bindings").get(0).getAsJsonObject();
      assertThat(binding.get("type").getAsString()).isEqualTo("kafkaTrigger");
      assertThat(binding.get("direction").getAsString()).isEqualTo("in");
      assertThat(binding.get("topic").getAsString()).isEqualTo("shop.orders");
      assertThat(binding.get("consumerGroup").getAsString()).isEqualTo("shop");
      assertThat(binding.get("brokerList").getAsString()).isEqualTo("%EVENTHUBS_KAFKA_BROKERS%");
      assertThat(binding.get("protocol").getAsString()).isEqualTo("saslSsl");
      assertThat(binding.get("authenticationMode").getAsString()).isEqualTo("plain");
      assertThat(binding.get("username").getAsString()).isEqualTo("$ConnectionString");
      assertThat(binding.get("password").getAsString()).isEqualTo("%EVENTHUBS_CONNECTION_STRING%");
      // As KafkaTriggerFilter of transport-kafka takes them
      assertThat(binding.get("dataType").getAsString()).isEqualTo("string");
      assertThat(binding.get("cardinality").getAsString()).isEqualTo("MANY");
      JsonObject retry = function.getAsJsonObject("retry");
      assertThat(retry.get("strategy").getAsString()).isEqualTo("exponentialBackoff");
      assertThat(retry.get("maxRetryCount").getAsInt()).isEqualTo(-1);
      assertThat(json(zip, "payments/function.json").getAsJsonArray("bindings").get(0).getAsJsonObject()
          .get("topic").getAsString()).isEqualTo("payments");

      JsonObject host = json(zip, "host.json");
      assertThat(host.getAsJsonObject("extensionBundle").get("id").getAsString())
          .isEqualTo("Microsoft.Azure.Functions.ExtensionBundle");
      assertThat(host.getAsJsonObject("extensionBundle").get("version").getAsString()).isEqualTo("[4.0.0, 5.0.0)");
      JsonObject kafka = host.getAsJsonObject("extensions").getAsJsonObject("kafka");
      assertThat(kafka.get("commitOnFailure").getAsBoolean()).isFalse();
      assertThat(kafka.get("maxRetries").getAsInt()).isEqualTo(-1);
      assertThat(host.getAsJsonObject("extensions").getAsJsonObject("http").get("routePrefix").getAsString()).isEmpty();
      assertThat(host.getAsJsonObject("customHandler").get("enableProxyingHttpRequest").getAsBoolean()).isTrue();
    }
  }

  @Test
  void aKafkaTriggerMustNotBeNamedAfterAFileOfTheImage() throws IOException {
    Path rootfs = rootfs("demo", "orders/data");
    assertThatThrownBy(() -> FunctionPackage.build(rootfs, List.of("/demo"),
        List.of(new KafkaTrigger("orders", "orders", "orders")), dir.resolve("package.zip")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("orders");
  }

  @Test
  void kafkaTriggersMustHaveNamesOfTheirOwn() throws IOException {
    Path rootfs = rootfs("demo");
    assertThatThrownBy(() -> FunctionPackage.build(rootfs, List.of("/demo"),
        List.of(new KafkaTrigger("orders", "orders", "a"), new KafkaTrigger("Orders", "refunds", "b")),
        dir.resolve("package.zip")))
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
