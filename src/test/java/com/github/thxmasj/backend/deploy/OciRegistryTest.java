package com.github.thxmasj.backend.deploy;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

public class OciRegistryTest {

  private HttpServer server;
  private URI base;
  /// The Authorization header of each request, or "-" for none, after its path
  private final List<String> requests = new ArrayList<>();
  /// The Basic credentials the token endpoint takes, besides none
  private String acceptedCredentials = "user:secret";

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    server.createContext("/token", exchange -> {
      String authorization = record(exchange);
      String query = exchange.getRequestURI().getQuery();
      if (!query.equals("service=registry.test&scope=repository:owner/app:pull")) {
        respond(exchange, 400, "{}", Map.of());
      } else if (authorization.equals("-")) {
        respond(exchange, 200, "{\"token\":\"anonymous\"}", Map.of());
      } else if (authorization.equals("Basic " + Base64.getEncoder().encodeToString(acceptedCredentials.getBytes(UTF_8)))) {
        respond(exchange, 200, "{\"access_token\":\"user\"}", Map.of());
      } else {
        respond(exchange, 401, "{}", Map.of());
      }
    });
    server.createContext("/v2/", exchange -> {
      String authorization = record(exchange);
      if (!exchange.getRequestURI().getPath().equals("/v2/owner/app/tags/list")) {
        respond(exchange, 404, "{}", Map.of());
      } else if (!authorization.startsWith("Bearer ")) {
        respond(exchange, 401, "{}", Map.of("WWW-Authenticate",
            "Bearer realm=\"" + base + "/token\",service=\"registry.test\",scope=\"repository:owner/app:pull\""));
      } else if (exchange.getRequestURI().getQuery() == null) {
        respond(exchange, 200, "{\"name\":\"owner/app\",\"tags\":[\"0.1.0\",\"main\"]}",
            Map.of("Link", "</v2/owner/app/tags/list?last=main&n=2>; rel=\"next\""));
      } else {
        respond(exchange, 200, "{\"name\":\"owner/app\",\"tags\":[\"0.2.0\"]}", Map.of());
      }
    });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private String record(HttpExchange exchange) {
    String authorization = Optional.ofNullable(exchange.getRequestHeaders().getFirst("Authorization")).orElse("-");
    requests.add(exchange.getRequestURI().getPath() + " " + authorization);
    return authorization;
  }

  private static void respond(HttpExchange exchange, int status, String body, Map<String, String> headers)
      throws IOException {
    headers.forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
    byte[] bytes = body.getBytes(UTF_8);
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  @Test
  void withoutCredentialsTheTagsAreListedWithAnAnonymousTokenPageByPage() {
    assertThat(new OciRegistry(base, Optional::empty).tags("owner/app")).containsExactly("0.1.0", "main", "0.2.0");
    assertThat(requests).containsExactly(
        "/v2/owner/app/tags/list -",
        "/token -",
        "/v2/owner/app/tags/list Bearer anonymous",
        "/v2/owner/app/tags/list Bearer anonymous");
  }

  @Test
  void withCredentialsTheTokenIsTheUsers() {
    new OciRegistry(base, () -> Optional.of("user:secret")).tags("owner/app");
    assertThat(requests).contains("/v2/owner/app/tags/list Bearer user").doesNotContain("/token -");
  }

  @Test
  void refusedCredentialsFallBackToAnAnonymousToken() {
    acceptedCredentials = "other:secret";
    assertThat(new OciRegistry(base, () -> Optional.of("user:secret")).tags("owner/app")).contains("0.2.0");
    assertThat(requests).contains("/token -", "/v2/owner/app/tags/list Bearer anonymous");
  }

  @Test
  void anUnknownPackageFails() {
    assertThatThrownBy(() -> new OciRegistry(base, Optional::empty).tags("owner/other"))
        .hasMessageContaining("No package 127.0.0.1/owner/other");
  }

  @Test
  void theChallengeGivesTheTokenEndpoint() {
    assertThat(OciRegistry.challenge(
        "Bearer realm=\"https://ghcr.io/token\",service=\"ghcr.io\",scope=\"repository:o/p:pull\""))
        .containsExactly(Map.entry("realm", "https://ghcr.io/token"), Map.entry("service", "ghcr.io"),
            Map.entry("scope", "repository:o/p:pull"));
  }

  @Test
  void theLinkGivesTheNextPage() {
    assertThat(OciRegistry.next("</v2/o/p/tags/list?last=1.0.0&n=100>; rel=\"next\""))
        .contains("/v2/o/p/tags/list?last=1.0.0&n=100");
    assertThat(OciRegistry.next("</v2/o/p/tags/list?n=100>; rel=\"prev\"")).isEmpty();
  }

  @Test
  void dockerLoginCredentialsAreThoseOfTheRegistrysHelperOrInAuthsOrOfTheStore() {
    var json = JsonMapper.shared();
    String auth = Base64.getEncoder().encodeToString("user:secret".getBytes(UTF_8));
    OciRegistry.HelperRunner helper = (name, registry) -> name.equals("store") || name.equals("ghcr")
        ? Optional.of("{\"ServerURL\":\"" + registry + "\",\"Username\":\"" + name + "\",\"Secret\":\"s\"}")
        : Optional.empty();

    assertThat(OciRegistry.dockerCredentials("ghcr.io", Optional.empty(), helper)).isEmpty();
    assertThat(OciRegistry.dockerCredentials("ghcr.io", Optional.of(json.readTree(
        "{\"credHelpers\":{\"ghcr.io\":\"ghcr\"},\"auths\":{\"ghcr.io\":{\"auth\":\"" + auth + "\"}}}")), helper))
        .contains("ghcr:s");
    assertThat(OciRegistry.dockerCredentials("ghcr.io", Optional.of(json.readTree(
        "{\"credsStore\":\"store\",\"auths\":{\"https://ghcr.io\":{\"auth\":\"" + auth + "\"}}}")), helper))
        .contains("user:secret");
    // Docker Desktop lists the registries of its store in auths without credentials
    assertThat(OciRegistry.dockerCredentials("ghcr.io", Optional.of(json.readTree(
        "{\"credsStore\":\"store\",\"auths\":{\"ghcr.io\":{}}}")), helper))
        .contains("store:s");
    assertThat(OciRegistry.dockerCredentials("ghcr.io", Optional.of(json.readTree(
        "{\"credsStore\":\"missing\"}")), helper))
        .isEmpty();
  }

}
