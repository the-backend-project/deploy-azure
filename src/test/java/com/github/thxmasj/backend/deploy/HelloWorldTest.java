package com.github.thxmasj.backend.deploy;

import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.functionsAppArgs;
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

/// Deploys the hello world demo of the backend libraries locally, the way the deployment to Azure does: runs its image
/// with `migrateArgs` as the migrate admin process, which may only create schemas and tables, and then runs the
/// function package built from the image with its launcher, as the Functions host does. Both are configured with the
/// environment variables the deployment sets. The image is built from the release of the backend libraries in
/// `backend.version` of the pom, which the apps of that release follow the conventions of.
///
/// `bin/test-hello-world.sh` builds the image, starts SQL Server with the database of the demo, and runs the tests with
/// the image in the system property `helloWorldImage`. Without it, this test is skipped. The package runs on the
/// machine itself, which must be `linux/amd64`, as Azure Functions is. The database is logged in to with passwords,
/// where Azure uses managed identities.
public class HelloWorldTest {

  private static final String IMAGE = System.getProperty("helloWorldImage", "");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @TempDir
  static Path dir;

  @BeforeAll
  static void imageIsBuilt() {
    assumeTrue(!IMAGE.isBlank(), "helloWorldImage is not set, see bin/test-hello-world.sh");
    assumeTrue(
        System.getProperty("os.name").equals("Linux") && System.getProperty("os.arch").equals("amd64"),
        "The function package runs on linux/amd64 only"
    );
  }

  @Test
  void theMigrateAdminProcessCreatesTheSchemaAndThePackageServesTheDemoOnItsPort() throws Exception {
    ContainerImage image = ContainerImage.inspect(IMAGE);

    // The host network, as the migrate admin process reaches the database where the test does
    List<String> migrate = new ArrayList<>(List.of("docker", "run", "--rm", "--network=host"));
    database(env("HELLO_WORLD_ADMIN_USER"), env("HELLO_WORLD_ADMIN_PASSWORD")).forEach((name, value) ->
        migrate.addAll(List.of("--env", name + "=" + value)));
    migrate.add("--env=DATABASE_ROLE=" + env("HELLO_WORLD_ROLE"));
    migrate.add(image.id());
    migrate.addAll(functionsAppArgs(IMAGE).build().migrateArgs());
    assertThat(run(migrate)).as("exit code of the migrate admin process").isZero();

    Path rootfs = dir.resolve("rootfs");
    image.export(rootfs);
    FunctionPackage functionPackage = FunctionPackage.build(rootfs, image.command(), dir.resolve("package.zip"));
    Path app = extract(functionPackage.file(), dir.resolve("app"));

    int port = freePort();
    ProcessBuilder builder = new ProcessBuilder("/bin/sh", app.resolve(FunctionPackage.LAUNCHER).toString())
        .redirectErrorStream(true);
    builder.environment().put("FUNCTIONS_CUSTOMHANDLER_PORT", Integer.toString(port));
    builder.environment().putAll(database(env("HELLO_WORLD_USER"), env("HELLO_WORLD_PASSWORD")));
    Process process = builder.start();
    List<String> lines = Collections.synchronizedList(new ArrayList<>());
    Thread output = Thread.ofVirtual().start(() -> collect(process, lines));
    try (HttpClient client = HttpClient.newHttpClient()) {
      awaitHealthy(client, port, process, lines);
      HttpResponse<String> response = get(client, port, "/");
      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(response.body()).contains("Hello, world!");
    } finally {
      process.destroy();
      if (!process.waitFor(30, TimeUnit.SECONDS))
        process.destroyForcibly();
      output.join(Duration.ofSeconds(5));
    }
    // The event of the greeting, which the alerts would count if it had a severity calling for attention
    assertThat(events(lines))
        .anySatisfy(event -> {
          assertThat(event.path("eventType").asString("")).isEqualTo("Greeting requested");
          assertThat(event.path("severity").asString("")).isEqualTo("INFO");
          assertThat(event.has("entityType")).isTrue();
          assertThat(event.path("eventNumber").isIntegralNumber()).isTrue();
        });
  }

  /// The database settings the deployment gives both the migrate admin process and the application, but the login,
  /// which is a managed identity in Azure
  private static Map<String, String> database(String user, String password) {
    return Map.of(
        "DATABASE_HOST", "localhost",
        "DATABASE_PORT", env("DATABASE_PORT"),
        "DATABASE_NAME", env("HELLO_WORLD_DATABASE"),
        "DATABASE_TRUST_SERVER_CERTIFICATE", "true",
        "DATABASE_USER", user,
        "DATABASE_PASSWORD", password
    );
  }

  private static String env(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank())
      throw new IllegalStateException(name + " is not set, see bin/test-hello-world.sh");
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
        System.out.println("hello-world: " + line);
        lines.add(line);
      }
    } catch (IOException e) {
      // The process was stopped
    }
  }

  private static void awaitHealthy(HttpClient client, int port, Process process, List<String> lines)
      throws InterruptedException, IOException {
    Instant deadline = Instant.now().plusSeconds(60);
    while (Instant.now().isBefore(deadline)) {
      if (!process.isAlive())
        throw new IllegalStateException("The application exited with " + process.exitValue() + ": " + lines);
      try {
        if (get(client, port, "/health").statusCode() == 200)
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
