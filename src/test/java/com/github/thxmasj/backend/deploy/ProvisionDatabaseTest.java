package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/// [ProvisionDatabase] as the function app runs it, against an identity endpoint of the test's and a database host
/// that refuses connections, as the database itself is only tested by deploying to Azure
public class ProvisionDatabaseTest {

  @Test
  void theAccessTokenIsReadFromTheResponseOfTheIdentityEndpoint() throws IOException {
    assertThat(ProvisionDatabase.accessTokenOf("""
        {"access_token":"eyJ0eXAi.abc-_","expires_on":"1766400000","resource":"https://database.windows.net/"}"""))
        .isEqualTo("eyJ0eXAi.abc-_");
    assertThat(ProvisionDatabase.accessTokenOf("{ \"access_token\" : \"token\" }")).isEqualTo("token");
    assertThatThrownBy(() -> ProvisionDatabase.accessTokenOf("{\"error\":\"invalid_request\"}"))
        .isInstanceOf(IOException.class);
  }

  @Test
  void theFunctionAsksForATokenOfTheAdministratorAndAnswersWithTheExitStatus() throws Exception {
    List<URI> tokenRequests = new CopyOnWriteArrayList<>();
    HttpServer identity = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    identity.createContext("/token", exchange -> {
      try (exchange) {
        tokenRequests.add(exchange.getRequestURI());
        boolean authorized = "secret".equals(exchange.getRequestHeaders().getFirst("X-IDENTITY-HEADER"));
        byte[] body = (authorized ? "{\"access_token\":\"token\"}" : "{}").getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(authorized ? 200 : 400, body.length);
        exchange.getResponseBody().write(body);
      }
    });
    identity.start();
    int port = freePort();
    HttpServer server = ProvisionDatabase.serve(port, Map.ofEntries(
        Map.entry("IDENTITY_ENDPOINT", "http://127.0.0.1:" + identity.getAddress().getPort() + "/token"),
        Map.entry("IDENTITY_HEADER", "secret"),
        Map.entry("DATABASE_ADMINISTRATOR_CLIENT_ID", "admin-client-id"),
        // Nothing listens on port 1433 of the machine running the tests
        Map.entry("DATABASE_HOST", "127.0.0.1"),
        Map.entry("DATABASE_NAME", "db"),
        Map.entry("DATABASE_USER", "shop"),
        Map.entry("DATABASE_CLIENT_ID", "00000000-0000-0000-0000-000000000001"),
        Map.entry("DATABASE_ROLE", "Shop"),
        Map.entry("DATABASE_SCHEMA", "shop"),
        Map.entry("DATABASE_MIGRATION_USER", "shop-migrate"),
        Map.entry("DATABASE_MIGRATION_CLIENT_ID", "00000000-0000-0000-0000-000000000002")
    ));
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = send(client, port, "POST", "/" + ProvisionDatabase.ROUTE);
      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(response.headers().firstValue(ProvisionDatabase.EXIT_STATUS_HEADER)).contains("1");
      assertThat(response.body()).startsWith("Provisioning failed: ").contains("SQLServerException");
      assertThat(tokenRequests).singleElement().satisfies(uri -> assertThat(uri.getRawQuery())
          .contains("resource=https%3A%2F%2Fdatabase.windows.net%2F")
          .contains("client_id=admin-client-id"));

      assertThat(send(client, port, "GET", "/" + ProvisionDatabase.ROUTE).statusCode()).isEqualTo(405);
      assertThat(send(client, port, "POST", "/other").statusCode()).isEqualTo(404);
    } finally {
      server.stop(0);
      identity.stop(0);
    }
  }

  @Test
  void theFunctionFailsWithoutTheEnvironmentOfTheFunctionApp() throws Exception {
    int port = freePort();
    HttpServer server = ProvisionDatabase.serve(port, Map.of());
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = send(client, port, "POST", "/" + ProvisionDatabase.ROUTE);
      assertThat(response.headers().firstValue(ProvisionDatabase.EXIT_STATUS_HEADER)).contains("1");
      assertThat(response.body()).contains("IDENTITY_ENDPOINT");
    } finally {
      server.stop(0);
    }
  }

  private static HttpResponse<String> send(HttpClient client, int port, String method, String path)
      throws IOException, InterruptedException {
    return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .method(method, HttpRequest.BodyPublishers.noBody())
        .build(), HttpResponse.BodyHandlers.ofString());
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

}
