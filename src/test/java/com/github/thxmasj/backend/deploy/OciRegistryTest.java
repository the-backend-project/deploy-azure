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
  /// The identity token the token endpoint takes as a refresh token
  private static final String IDENTITY_TOKEN = "refresh";
  /// Whether the registry asks for the user name and password itself rather than for a token
  private boolean basicRegistry;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    server.createContext("/token", exchange -> {
      String authorization = record(exchange);
      if (exchange.getRequestMethod().equals("POST")) {
        String form = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
        respond(exchange, form.equals("service=registry.test&scope=repository%3Aowner%2Fapp%3Apull"
            + "&grant_type=refresh_token&client_id=deploy-azure&refresh_token=" + IDENTITY_TOKEN)
            ? 200 : 401, "{\"access_token\":\"identity\"}", Map.of());
        return;
      }
      String query = exchange.getRequestURI().getQuery();
      if (!query.equals("service=registry.test&scope=repository:owner/app:pull")) {
        respond(exchange, 400, "{}", Map.of());
      } else if (authorization.equals("-")) {
        respond(exchange, 200, "{\"token\":\"anonymous\"}", Map.of());
      } else if (authorization.equals(basic(acceptedCredentials))) {
        respond(exchange, 200, "{\"access_token\":\"user\"}", Map.of());
      } else {
        respond(exchange, 401, "{}", Map.of());
      }
    });
    server.createContext("/v2/", exchange -> {
      String authorization = record(exchange);
      if (!exchange.getRequestURI().getPath().equals("/v2/owner/app/tags/list")) {
        respond(exchange, 404, "{}", Map.of());
      } else if (basicRegistry) {
        if (authorization.equals(basic(acceptedCredentials)))
          respond(exchange, 200, "{\"name\":\"owner/app\",\"tags\":[\"1.0.0\"]}", Map.of());
        else
          respond(exchange, 401, "{}", Map.of("WWW-Authenticate", "Basic realm=\"Registry\""));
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

  private static String basic(String userPassword) {
    return "Basic " + Base64.getEncoder().encodeToString(userPassword.getBytes(UTF_8));
  }

  private OciRegistry registry(Optional<OciRegistry.Credential> credential) {
    return new OciRegistry("registry.test", base, () -> credential);
  }

  private static OciRegistry.Credential credential(String user, String secret) {
    return new OciRegistry.Credential(user, secret);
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
    assertThat(registry(Optional.empty()).tags("owner/app")).containsExactly("0.1.0", "main", "0.2.0");
    assertThat(requests).containsExactly(
        "/v2/owner/app/tags/list -",
        "/token -",
        "/v2/owner/app/tags/list Bearer anonymous",
        "/v2/owner/app/tags/list Bearer anonymous");
  }

  @Test
  void withCredentialsTheTokenIsTheUsers() {
    registry(Optional.of(credential("user", "secret"))).tags("owner/app");
    assertThat(requests).contains("/v2/owner/app/tags/list Bearer user").doesNotContain("/token -");
  }

  @Test
  void refusedCredentialsFallBackToAnAnonymousToken() {
    acceptedCredentials = "other:secret";
    assertThat(registry(Optional.of(credential("user", "secret"))).tags("owner/app")).contains("0.2.0");
    assertThat(requests).contains("/token -", "/v2/owner/app/tags/list Bearer anonymous");
  }

  @Test
  void anUnknownPackageFails() {
    assertThatThrownBy(() -> registry(Optional.empty()).tags("owner/other"))
        .hasMessageContaining("No repository registry.test/owner/other");
  }

  @Test
  void anIdentityTokenIsExchangedForATokenAsARefreshToken() {
    assertThat(registry(Optional.of(OciRegistry.Credential.identityToken(IDENTITY_TOKEN))).tags("owner/app"))
        .contains("0.2.0");
    assertThat(requests).contains("/v2/owner/app/tags/list Bearer identity")
        .doesNotContain("/v2/owner/app/tags/list Bearer anonymous");
  }

  @Test
  void aRegistryAskingForBasicAuthenticationGetsTheCredentials() {
    basicRegistry = true;
    assertThat(registry(Optional.of(credential("user", "secret"))).tags("owner/app")).containsExactly("1.0.0");
    assertThat(requests).containsExactly("/v2/owner/app/tags/list -",
        "/v2/owner/app/tags/list " + basic("user:secret"));
  }

  @Test
  void aRegistryAskingForBasicAuthenticationFailsWithoutOrWithRefusedCredentials() {
    basicRegistry = true;
    assertThatThrownBy(() -> registry(Optional.empty()).tags("owner/app"))
        .hasMessageContaining("asks for a user name and password");
    assertThatThrownBy(() -> registry(Optional.of(credential("user", "wrong"))).tags("owner/app"))
        .hasMessageContaining("refused to list the tags");
  }

  @Test
  void theHostOfARegistryHasADotOrAPortOrIsLocalhost() {
    assertThat(OciRegistry.isHost("ghcr.io")).isTrue();
    assertThat(OciRegistry.isHost("registry:5000")).isTrue();
    assertThat(OciRegistry.isHost("localhost")).isTrue();
    assertThat(OciRegistry.isHost("the-backend-project")).isFalse();
    assertThat(OciRegistry.isHost("https:")).isFalse();
    assertThat(OciRegistry.isHost("registry:http")).isFalse();
    assertThatThrownBy(() -> OciRegistry.tagsOf("https://ghcr.io/owner/app"))
        .hasMessageContaining("doesn't begin with the host of its registry");
    assertThatThrownBy(() -> OciRegistry.tagsOf("the-backend-project/app"))
        .hasMessageContaining("doesn't begin with the host of its registry");
  }

  @Test
  void theApiOfDockerHubIsOnAHostOfItsOwnAndLoopbackRegistriesAreHttp() {
    assertThat(OciRegistry.base("docker.io")).isEqualTo(URI.create("https://registry-1.docker.io"));
    assertThat(OciRegistry.base("ghcr.io")).isEqualTo(URI.create("https://ghcr.io"));
    assertThat(OciRegistry.base("example.azurecr.io")).isEqualTo(URI.create("https://example.azurecr.io"));
    assertThat(OciRegistry.base("localhost:5000")).isEqualTo(URI.create("http://localhost:5000"));
    assertThat(OciRegistry.base("127.0.0.1:5000")).isEqualTo(URI.create("http://127.0.0.1:5000"));
    assertThat(OciRegistry.base("127.corp.example.com")).isEqualTo(URI.create("https://127.corp.example.com"));
    assertThat(OciRegistry.base("127.0.0.1.nip.io")).isEqualTo(URI.create("https://127.0.0.1.nip.io"));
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
        .contains(credential("ghcr", "s"));
    assertThat(OciRegistry.dockerCredentials("ghcr.io", Optional.of(json.readTree(
        "{\"credsStore\":\"store\",\"auths\":{\"https://ghcr.io\":{\"auth\":\"" + auth + "\"}}}")), helper))
        .contains(credential("user", "secret"));
    // Docker Desktop lists the registries of its store in auths without credentials
    assertThat(OciRegistry.dockerCredentials("ghcr.io", Optional.of(json.readTree(
        "{\"credsStore\":\"store\",\"auths\":{\"ghcr.io\":{}}}")), helper))
        .contains(credential("store", "s"));
    assertThat(OciRegistry.dockerCredentials("ghcr.io", Optional.of(json.readTree(
        "{\"credsStore\":\"missing\"}")), helper))
        .isEmpty();
  }

  @Test
  void dockerHubsCredentialsAreUnderItsOwnKey() {
    var json = JsonMapper.shared();
    String auth = Base64.getEncoder().encodeToString("user:secret".getBytes(UTF_8));
    OciRegistry.HelperRunner helper = (name, registry) -> Optional.of(
        "{\"ServerURL\":\"" + registry + "\",\"Username\":\"" + registry + "\",\"Secret\":\"s\"}");

    assertThat(OciRegistry.dockerCredentials("docker.io", Optional.of(json.readTree(
        "{\"auths\":{\"https://index.docker.io/v1/\":{\"auth\":\"" + auth + "\"}}}")), helper))
        .contains(credential("user", "secret"));
    assertThat(OciRegistry.dockerCredentials("docker.io", Optional.of(json.readTree(
        "{\"credsStore\":\"store\"}")), helper))
        .contains(credential("https://index.docker.io/v1/", "s"));
  }

  @Test
  void anIdentityTokenOfDockerLoginIsTakenAsOne() {
    var json = JsonMapper.shared();
    String auth = Base64.getEncoder().encodeToString("00000000-0000-0000-0000-000000000000:".getBytes(UTF_8));
    OciRegistry.HelperRunner helper = (name, registry) -> Optional.of(
        "{\"ServerURL\":\"" + registry + "\",\"Username\":\"<token>\",\"Secret\":\"t\"}");

    assertThat(OciRegistry.dockerCredentials("example.azurecr.io", Optional.of(json.readTree(
        "{\"auths\":{\"example.azurecr.io\":{\"auth\":\"" + auth + "\",\"identitytoken\":\"t\"}}}")), helper))
        .hasValueSatisfying(c -> assertThat(c.isIdentityToken()).isTrue())
        .contains(OciRegistry.Credential.identityToken("t"));
    assertThat(OciRegistry.dockerCredentials("example.azurecr.io", Optional.of(json.readTree(
        "{\"credsStore\":\"store\"}")), helper))
        .hasValueSatisfying(c -> assertThat(c.isIdentityToken()).isTrue());
  }

}
