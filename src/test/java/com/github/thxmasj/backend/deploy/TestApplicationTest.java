package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/// Deploys the test application of this repository locally, the way the deployment to Azure does: runs its image
/// with `migrateArgs` as the migrate admin process, which may only create schemas and tables, and then runs the
/// function package built from the image with its launcher, as the Functions host does. Both are configured with the
/// environment variables the deployment sets. The test application, in `src/test/app`, does what the README requires of
/// an application and nothing more, so the test shows that the deployment relies on no more than that: its migrate
/// admin process creates a table, which its endpoint reads, logged in as a user which may only do what the migrate admin
/// process granted its role, and it writes a line for monitoring.
///
/// `bin/test-application.sh` builds the image, or takes the one in `TEST_IMAGE`, starts SQL Server with the database of
/// the test application, and runs the tests with the image in the system property `testImage`. Without it, this test
/// is skipped. The package runs on the machine itself, which must be `linux/amd64`, as Azure Functions is. The database
/// is logged in to with passwords, where Azure uses managed identities.
public class TestApplicationTest {

  private static final String IMAGE = System.getProperty("testImage", "");
  /// The tag `bin/test-application.sh` builds the test application with, whose greeting and line for monitoring the test
  /// checks. Another image is only expected to answer.
  private static final String TEST_APPLICATION = "test-application";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @TempDir
  static Path dir;

  @BeforeAll
  static void imageIsBuilt() {
    assumeTrue(!IMAGE.isBlank(), "testImage is not set, see bin/test-application.sh");
    assumeTrue(
        System.getProperty("os.name").equals("Linux") && System.getProperty("os.arch").equals("amd64"),
        "The function package runs on linux/amd64 only"
    );
  }

  @Test
  void theMigrateAdminProcessCreatesTheSchemaAndThePackageServesTheApplicationOnItsPort() throws Exception {
    ContainerImage image = ContainerImage.inspect(IMAGE);

    // The host network, as the migrate admin process reaches the database where the test does
    List<String> migrate = new ArrayList<>(List.of("docker", "run", "--rm", "--network=host"));
    database(env("TEST_ADMIN_USER"), env("TEST_ADMIN_PASSWORD")).forEach((name, value) ->
        migrate.addAll(List.of("--env", name + "=" + value)));
    migrate.add("--env=DATABASE_ROLE=" + env("TEST_ROLE"));
    migrate.add(image.id());
    migrate.addAll(FunctionsAppArgs.Database.database().build().migrateArgs());
    assertThat(run(migrate)).as("exit code of the migrate admin process").isZero();

    Path rootfs = dir.resolve("rootfs");
    image.export(rootfs);
    FunctionPackage functionPackage = FunctionPackage.build(rootfs, image.command(), dir.resolve("package.zip"));
    Path app = extract(functionPackage.file(), dir.resolve("app"));

    int port = freePort();
    ProcessBuilder builder = new ProcessBuilder("/bin/sh", app.resolve(FunctionPackage.LAUNCHER).toString())
        .redirectErrorStream(true);
    builder.environment().put("FUNCTIONS_CUSTOMHANDLER_PORT", Integer.toString(port));
    builder.environment().putAll(database(env("TEST_USER"), env("TEST_PASSWORD")));
    Process process = builder.start();
    List<String> lines = Collections.synchronizedList(new ArrayList<>());
    Thread output = Thread.ofVirtual().start(() -> collect(process, lines));
    try (HttpClient client = HttpClient.newHttpClient()) {
      awaitListening(client, port, process, lines);
      HttpResponse<String> response = get(client, port, "/");
      assertThat(response.statusCode()).isEqualTo(200);
      if (IMAGE.equals(TEST_APPLICATION))
        assertThat(response.body()).isEqualTo("Hello from the database");
    } finally {
      process.destroy();
      if (!process.waitFor(30, TimeUnit.SECONDS))
        process.destroyForcibly();
      output.join(Duration.ofSeconds(5));
    }
    if (!IMAGE.equals(TEST_APPLICATION))
      return;
    // The line of the greeting, with the fields the query of the alerts reads, as the README describes them
    assertThat(events(lines))
        .anySatisfy(event -> {
          assertThat(event.path("severity").asString("")).isIn("INFO", "WARNING", "ERROR", "CRITICAL");
          for (String field : List.of("entityType", "eventType", "entityId", "correlationId", "message"))
            assertThat(event.path(field).isString()).as(field).isTrue();
          assertThat(event.path("eventNumber").isIntegralNumber()).isTrue();
        });
  }

  /// The database settings the deployment gives both the migrate admin process and the application, but the login,
  /// which is a managed identity in Azure
  private static Map<String, String> database(String user, String password) {
    return Map.of(
        "DATABASE_HOST", "localhost",
        "DATABASE_PORT", env("DATABASE_PORT"),
        "DATABASE_NAME", env("TEST_DATABASE"),
        "DATABASE_TRUST_SERVER_CERTIFICATE", "true",
        "DATABASE_USER", user,
        "DATABASE_PASSWORD", password
    );
  }

  private static String env(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank())
      throw new IllegalStateException(name + " is not set, see bin/test-application.sh");
    return value;
  }

  private static int run(List<String> command) throws IOException, InterruptedException {
    Process process = new ProcessBuilder(command).inheritIO().start();
    if (!process.waitFor(5, TimeUnit.MINUTES)) {
      process.destroyForcibly();
      throw new IllegalStateException(command.getFirst() + " did not exit within 5 minutes");
    }
    return process.exitValue();
  }

  /// Extracts the package with the permissions of its entries, as the Functions host does
  private static Path extract(Path zipFile, Path target) throws IOException {
    try (FileSystem zip = FileSystems.newFileSystem(zipFile, Map.of("enablePosixFileAttributes", "true"));
         Stream<Path> walk = Files.walk(zip.getPath("/"))) {
      for (Path entry : walk.filter(Files::isRegularFile).toList()) {
        Path file = target.resolve(entry.toString().substring(1));
        Files.createDirectories(file.getParent());
        Files.copy(entry, file);
        Files.setPosixFilePermissions(file,
            Files.getFileAttributeView(entry, PosixFileAttributeView.class).readAttributes().permissions());
      }
    }
    return target;
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static void collect(Process process, List<String> lines) {
    try (BufferedReader reader = new BufferedReader(
        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      for (String line = reader.readLine(); line != null; line = reader.readLine()) {
        System.out.println("application: " + line);
        lines.add(line);
      }
    } catch (IOException e) {
      // The process was stopped
    }
  }

  /// Waits until the application answers, whatever it answers
  private static void awaitListening(HttpClient client, int port, Process process, List<String> lines)
      throws InterruptedException, IOException {
    Instant deadline = Instant.now().plusSeconds(60);
    while (Instant.now().isBefore(deadline)) {
      if (!process.isAlive())
        throw new IllegalStateException("The application exited with " + process.exitValue() + ": " + lines);
      try {
        get(client, port, "/");
        return;
      } catch (ConnectException | HttpTimeoutException e) {
        // Not listening yet
      }
      Thread.sleep(500);
    }
    throw new IllegalStateException("The application did not answer on port " + port + " within 60 seconds: " + lines);
  }

  private static HttpResponse<String> get(HttpClient client, int port, String path)
      throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(10)).build(),
        HttpResponse.BodyHandlers.ofString()
    );
  }

  private static List<JsonNode> events(List<String> lines) {
    synchronized (lines) {
      return lines.stream()
          .filter(line -> line.startsWith("{"))
          .map(line -> {
            try {
              return JSON.readTree(line);
            } catch (RuntimeException e) {
              return null;
            }
          })
          .filter(line -> line != null && line.has("severity"))
          .toList();
    }
  }

}
