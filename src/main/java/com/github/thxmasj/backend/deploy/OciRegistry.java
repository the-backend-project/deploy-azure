package com.github.thxmasj.backend.deploy;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/// The tags of the repositories of an OCI registry, such as ghcr.io, listed with the registry API
/// (`GET /v2/<name>/tags/list`), which needs a token even for a public repository at ghcr.io. The token comes from the
/// registry's token endpoint, which its `WWW-Authenticate` names: with the credentials of `docker login` for the
/// registry, if there are any, or else anonymously.
final class OciRegistry {

  /// GitHub's container registry, which the releases are published to
  static final String GHCR = "ghcr.io";

  private static final JsonMapper JSON = JsonMapper.shared();
  private static final Pattern PARAMETER = Pattern.compile("(\\w+)=\"([^\"]*)\"");
  private static final Pattern NEXT = Pattern.compile("<([^>]+)>\\s*;\\s*rel=\"?next\"?");

  private final URI base;
  private final Credentials credentials;
  private final HttpClient http = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(30))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  /// ghcr.io, with the credentials of `docker login`
  OciRegistry() {
    this(URI.create("https://" + GHCR), () -> dockerCredentials(GHCR, dockerConfig(),
        OciRegistry::credentialHelper));
  }

  /// @param base the registry's URL, without a path
  /// @param credentials the user name and password to get a token with, if any
  OciRegistry(URI base, Credentials credentials) {
    this.base = base;
    this.credentials = credentials;
  }

  /// The user name and password of a registry
  interface Credentials {

    /// @return `user:password`, if there are credentials
    Optional<String> get();

  }

  /// The tags of a repository, such as `the-backend-project/hello-world-api`
  List<String> tags(String repository) {
    List<String> tags = new ArrayList<>();
    URI uri = base.resolve("/v2/" + repository + "/tags/list");
    String token = null;
    while (uri != null) {
      HttpResponse<String> response = get(uri, token == null ? null : "Bearer " + token);
      if (response.statusCode() == 401 && token == null) {
        URI unauthorized = uri;
        token = token(repository, response.headers().firstValue("WWW-Authenticate").orElseThrow(() ->
            new IllegalStateException(unauthorized + " answered 401 without WWW-Authenticate")));
        continue;
      }
      if (response.statusCode() == 404)
        throw new IllegalArgumentException("No package " + base.getHost() + "/" + repository
            + ", or it is private and docker login has no credentials for " + base.getHost() + " that can read it");
      if (response.statusCode() != 200)
        throw new IllegalStateException("GET " + uri + " answered " + response.statusCode() + ": " + response.body());
      JsonNode names = JSON.readTree(response.body()).path("tags");
      names.forEach(name -> tags.add(name.asString()));
      URI current = uri;
      uri = response.headers().firstValue("Link").flatMap(OciRegistry::next).map(current::resolve).orElse(null);
    }
    return tags;
  }

  /// A token to pull from the repository, from the token endpoint the challenge names, with the credentials if there
  /// are any, or else anonymously, also when the credentials are refused
  private String token(String repository, String challenge) {
    Map<String, String> parameters = challenge(challenge);
    String realm = parameters.get("realm");
    if (realm == null || !challenge.regionMatches(true, 0, "Bearer ", 0, 7))
      throw new IllegalStateException(base.getHost() + " asks for an authentication other than a bearer token: "
          + challenge);
    StringBuilder query = new StringBuilder();
    if (parameters.containsKey("service"))
      query.append("service=").append(URLEncoder.encode(parameters.get("service"), UTF_8)).append('&');
    query.append("scope=").append(URLEncoder.encode("repository:" + repository + ":pull", UTF_8));
    URI uri = URI.create(realm + (realm.contains("?") ? "&" : "?") + query);
    Optional<String> userPassword = credentials.get();
    HttpResponse<String> response = null;
    if (userPassword.isPresent()) {
      response = get(uri, "Basic " + Base64.getEncoder().encodeToString(userPassword.get().getBytes(UTF_8)));
      if (response.statusCode() != 200)
        System.err.println("The token endpoint of " + base.getHost() + " refused the credentials of docker login ("
            + response.statusCode() + "), trying without");
    }
    if (response == null || response.statusCode() != 200)
      response = get(uri, null);
    if (response.statusCode() == 401 || response.statusCode() == 403)
      throw new IllegalArgumentException(base.getHost() + " lets no one read " + repository + " without credentials:"
          + " it is private, or there is no such package. Log in with docker login " + base.getHost() + " to read a"
          + " private package.");
    if (response.statusCode() != 200)
      throw new IllegalStateException("GET " + uri + " answered " + response.statusCode() + ": " + response.body());
    JsonNode body = JSON.readTree(response.body());
    JsonNode token = body.hasNonNull("token") ? body.get("token") : body.get("access_token");
    if (token == null)
      throw new IllegalStateException("The token endpoint of " + base.getHost() + " gave no token");
    return token.asString();
  }

  private HttpResponse<String> get(URI uri, String authorization) {
    var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).GET();
    if (authorization != null)
      request.header("Authorization", authorization);
    try {
      return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    } catch (IOException e) {
      throw new UncheckedIOException("GET " + uri + " failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /// The parameters of a `WWW-Authenticate` challenge, such as
  /// `Bearer realm="https://ghcr.io/token",service="ghcr.io",scope="repository:o/p:pull"`
  static Map<String, String> challenge(String challenge) {
    Map<String, String> parameters = new LinkedHashMap<>();
    Matcher matcher = PARAMETER.matcher(challenge);
    while (matcher.find())
      parameters.put(matcher.group(1), matcher.group(2));
    return parameters;
  }

  /// The next page of a `Link` header, such as `</v2/o/p/tags/list?last=1.0.0&n=100>; rel="next"`
  static Optional<String> next(String link) {
    Matcher matcher = NEXT.matcher(link);
    return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
  }

  /// The configuration file of the Docker CLI, which `docker login` stores the credentials in or names the helper
  /// that keeps them
  private static Optional<JsonNode> dockerConfig() {
    String directory = System.getenv("DOCKER_CONFIG");
    Path file = directory != null && !directory.isBlank()
        ? Path.of(directory, "config.json")
        : Path.of(System.getProperty("user.home"), ".docker", "config.json");
    if (!Files.isRegularFile(file))
      return Optional.empty();
    try {
      return Optional.of(JSON.readTree(Files.readString(file)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (RuntimeException e) {
      System.err.println("Ignoring " + file + ", which isn't JSON: " + e.getMessage());
      return Optional.empty();
    }
  }

  /// The credentials `docker login` stored for the registry: those of its helper in `credHelpers`, those in `auths`,
  /// or those of the helper in `credsStore`, the first there are
  ///
  /// @param helper runs `docker-credential-<helper> get` for the registry, giving its output, or nothing if it fails
  static Optional<String> dockerCredentials(String registry, Optional<JsonNode> config, HelperRunner helper) {
    if (config.isEmpty())
      return Optional.empty();
    JsonNode root = config.get();
    String hostHelper = root.path("credHelpers").path(registry).asString("");
    if (!hostHelper.isEmpty())
      return helper(helper, hostHelper, registry);
    JsonNode auths = root.path("auths");
    for (String key : List.of(registry, "https://" + registry)) {
      String auth = auths.path(key).path("auth").asString("");
      if (!auth.isEmpty())
        return Optional.of(new String(Base64.getDecoder().decode(auth), UTF_8));
    }
    String store = root.path("credsStore").asString("");
    if (!store.isEmpty())
      return helper(helper, store, registry);
    return Optional.empty();
  }

  private static Optional<String> helper(HelperRunner helper, String name, String registry) {
    return helper.get(name, registry).flatMap(output -> {
      JsonNode credentials = JSON.readTree(output);
      String user = credentials.path("Username").asString("");
      String secret = credentials.path("Secret").asString("");
      return user.isEmpty() || secret.isEmpty() ? Optional.empty() : Optional.of(user + ":" + secret);
    });
  }

  /// A Docker credential helper
  interface HelperRunner {

    /// Runs `docker-credential-<name> get` with the registry on stdin
    ///
    /// @return what it wrote to stdout, or nothing if it failed, as it does for a registry it has nothing for
    Optional<String> get(String name, String registry);

  }

  private static Optional<String> credentialHelper(String name, String registry) {
    try {
      Process process = new ProcessBuilder("docker-credential-" + name, "get")
          .redirectError(ProcessBuilder.Redirect.DISCARD)
          .start();
      try (var stdin = process.getOutputStream()) {
        stdin.write(registry.getBytes(UTF_8));
      }
      String output = new String(process.getInputStream().readAllBytes(), UTF_8);
      return process.waitFor() == 0 ? Optional.of(output) : Optional.empty();
    } catch (IOException e) {
      System.err.println("The credential helper docker-credential-" + name + " failed: " + e.getMessage());
      return Optional.empty();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

}
