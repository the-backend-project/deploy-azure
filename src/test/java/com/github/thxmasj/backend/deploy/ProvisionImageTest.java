package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// Runs the image of [ProvisionDatabase], built by `provision/Dockerfile`, locally, the way the function app
/// provisioning the database does: builds its package and runs it with its launcher, as the Functions host does. It
/// gets an access token from an identity endpoint of the test's, and connects to a database host that refuses
/// connections, as the database is only tested by deploying to Azure. That it answers with the driver's error shows
/// that the native executable serves the function and runs mssql-jdbc.
///
/// `bin/test-application.sh` builds the image and runs the tests with it in the system property
/// `provisionTestImage`. Without it, this test is skipped. The package runs on the machine itself, which must be
/// `linux/amd64`, as Azure Functions is.
public class ProvisionImageTest {

  private static final String IMAGE = System.getProperty("provisionTestImage", "");

  @TempDir
  static Path dir;

  @BeforeAll
  static void imageIsBuilt() {
    assumeTrue(!IMAGE.isBlank(), "provisionTestImage is not set, see bin/test-application.sh");
    assumeTrue(
        System.getProperty("os.name").equals("Linux") && System.getProperty("os.arch").equals("amd64"),
        "The function package runs on linux/amd64 only"
    );
  }

  @Test
  void thePackageProvisionsWithATokenOfTheAdministrator() throws Exception {
    ContainerImage image = ContainerImage.inspect(IMAGE);
    Path rootfs = dir.resolve("rootfs");
    image.export(rootfs);
    FunctionPackage functionPackage = FunctionPackage.buildProvisioning(rootfs, image.command(),
        dir.resolve("provision.zip"));
    Path app = TestApplicationTest.extract(functionPackage.file(), dir.resolve("app"));

    HttpServer identity = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    identity.createContext("/token", exchange -> {
      try (exchange) {
        byte[] body = "{\"access_token\":\"token\"}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
      }
    });
    identity.start();
    int port = TestApplicationTest.freePort();
    ProcessBuilder builder = new ProcessBuilder("/bin/sh", app.resolve(FunctionPackage.LAUNCHER).toString())
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.INHERIT);
    builder.environment().put("FUNCTIONS_CUSTOMHANDLER_PORT", Integer.toString(port));
    builder.environment().put("IDENTITY_ENDPOINT", "http://127.0.0.1:" + identity.getAddress().getPort() + "/token");
    builder.environment().put("IDENTITY_HEADER", "secret");
    builder.environment().put("DATABASE_ADMINISTRATOR_CLIENT_ID", "admin-client-id");
    // Nothing listens on port 1433 of the machine running the tests
    builder.environment().put("DATABASE_HOST", "127.0.0.1");
    builder.environment().put("DATABASE_NAME", "db");
    builder.environment().put("DATABASE_USER", "shop");
    builder.environment().put("DATABASE_CLIENT_ID", "00000000-0000-0000-0000-000000000001");
    builder.environment().put("DATABASE_ROLE", "Shop");
    builder.environment().put("DATABASE_SCHEMA", "shop");
    builder.environment().put("DATABASE_MIGRATION_USER", "shop-migrate");
    builder.environment().put("DATABASE_MIGRATION_CLIENT_ID", "00000000-0000-0000-0000-000000000002");
    Process process = builder.start();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = provision(client, port, process);
      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(response.headers().firstValue(FunctionPackage.EXIT_STATUS_HEADER)).contains("1");
      assertThat(response.body()).contains("SQLServerException", "127.0.0.1");
    } finally {
      process.destroy();
      if (!process.waitFor(30, TimeUnit.SECONDS))
        process.destroyForcibly();
      identity.stop(0);
    }
  }

  /// Calls the function once it listens
  private static HttpResponse<String> provision(HttpClient client, int port, Process process)
      throws IOException, InterruptedException {
    HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/" + ProvisionDatabase.ROUTE))
        .POST(HttpRequest.BodyPublishers.noBody())
        .timeout(Duration.ofSeconds(60))
        .build();
    Instant deadline = Instant.now().plusSeconds(60);
    while (Instant.now().isBefore(deadline)) {
      if (!process.isAlive())
        throw new IllegalStateException("The provisioning exited with " + process.exitValue());
      try {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
      } catch (ConnectException e) {
        // Not listening yet
      }
      Thread.sleep(500);
    }
    throw new IllegalStateException("The provisioning did not listen on port " + port + " within 60 seconds");
  }

}
