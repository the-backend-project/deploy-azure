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

/// The tags of the repositories of an OCI registry, such as ghcr.io, docker.io or an Azure Container Registry, listed
/// with the registry API (`GET /v2/<name>/tags/list`). A registry which asks for a bearer token, as most do even for a
/// public repository, names its token endpoint in its `WWW-Authenticate`, which gives the token: with the credentials of
/// `docker login` for the registry, if there are any, or else anonymously. One which asks for Basic authentication gets
/// the credentials of `docker login` instead, and one which asks for none gets none.
final class OciRegistry {

  /// The host Docker gives a reference without one, Docker Hub's
  static final String DOCKER_HUB = "docker.io";
  /// The host of Docker Hub's registry API
  private static final String DOCKER_HUB_API = "registry-1.docker.io";
  /// The key of Docker Hub in the configuration of the Docker CLI
  private static final String DOCKER_HUB_KEY = "https://index.docker.io/v1/";
  /// The user name a credential helper gives with an identity token, a refresh token of the registry's OAuth 2 token
  /// endpoint, as for `az acr login`
  private static final String IDENTITY_TOKEN_USER = "<token>";

  private static final JsonMapper JSON = JsonMapper.shared();
  private static final Pattern PARAMETER = Pattern.compile("(\\w+)=\"([^\"]*)\"");
  private static final Pattern NEXT = Pattern.compile("<([^>]+)>\\s*;\\s*rel=\"?next\"?");

  private final String host;
  private final URI base;
  private final Credentials credentials;
  private final HttpClient http = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(30))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  /// The registry of the host, with the credentials of `docker login` for it
  ///
  /// @param host the host of the registry as it is given in a reference, such as `ghcr.io`, `docker.io` or
  ///     `localhost:5000`
  static OciRegistry of(String host) {
    return new OciRegistry(host, base(host), () -> dockerCredentials(host, dockerConfig(),
        OciRegistry::credentialHelper));
  }

  /// @param host the host of the registry as it is given in a reference, for messages
  /// @param base the registry's URL, without a path
  /// @param credentials the credentials to authenticate with, if any
  OciRegistry(String host, URI base, Credentials credentials) {
    this.host = host;
    this.base = base;
    this.credentials = credentials;
  }

  /// The tags of a repository given with its registry, such as `ghcr.io/the-backend-project/hello-world-api`, with the
  /// credentials of `docker login` for the registry
  static List<String> tagsOf(String repository) {
    int slash = repository.indexOf('/');
    if (slash < 0 || !isHost(repository.substring(0, slash)))
      throw new IllegalArgumentException("The repository " + repository + " doesn't begin with the host of its"
          + " registry, as in ghcr.io/" + repository);
    return of(repository.substring(0, slash)).tags(repository.substring(slash + 1));
  }

  /// Whether the first part of a reference is the host of a registry, as Docker tells: it has a dot or a port, or is
  /// `localhost`. A colon is only that of a port, followed by its digits, so that a URL, such as
  /// `https://ghcr.io/owner`, isn't taken for a reference to a registry.
  static boolean isHost(String part) {
    return part.matches("[^:]+(:\\d+)?") && (part.contains(".") || part.contains(":") || part.equals("localhost"));
  }

  /// The URL of the registry API of a host: HTTPS, but HTTP on the loopback interface, as Docker allows, and Docker
  /// Hub's API host for docker.io. Only `localhost` and the literal addresses of the loopback interface are taken for
  /// it, not a name that merely begins with `127.`, so that credentials never go to another host without TLS.
  static URI base(String host) {
    if (host.equals(DOCKER_HUB) || host.equals("index.docker.io"))
      return URI.create("https://" + DOCKER_HUB_API);
    String name = host.replaceFirst(":\\d+$", "");
    boolean loopback = name.equals("localhost") || name.matches("127(\\.\\d{1,3}){3}") || name.equals("[::1]");
    return URI.create((loopback ? "http://" : "https://") + host);
  }

  /// The credentials of a registry
  interface Credentials {

    /// @return the credentials, if there are any
    Optional<Credential> get();

  }

  /// The credentials of a registry: a user name and password, or, with the user name `<token>`, an identity
  /// token, which the token endpoint exchanges for a token as a refresh token
  ///
  /// @param user the user name
  /// @param secret the password, or the identity token
  record Credential(String user, String secret) {

    /// An identity token
    static Credential identityToken(String token) {
      return new Credential(IDENTITY_TOKEN_USER, token);
    }

    boolean isIdentityToken() {
      return user.equals(IDENTITY_TOKEN_USER);
    }

    String basic() {
      return "Basic " + Base64.getEncoder().encodeToString((user + ":" + secret).getBytes(UTF_8));
    }

  }

  /// The tags of a repository of the registry, such as `the-backend-project/hello-world-api`. A repository of Docker
  /// Hub without a namespace, such as `nginx`, is one of `library`, as Docker reads it.
  List<String> tags(String repository) {
    if (base.getHost().equals(DOCKER_HUB_API) && !repository.contains("/"))
      repository = "library/" + repository;
    List<String> tags = new ArrayList<>();
    URI uri = base.resolve("/v2/" + repository + "/tags/list");
    String authorization = null;
    while (uri != null) {
      HttpResponse<String> response = get(uri, authorization);
      if (response.statusCode() == 401 && authorization == null) {
        URI unauthorized = uri;
        authorization = authorization(repository, response.headers().firstValue("WWW-Authenticate").orElseThrow(() ->
            new IllegalStateException(unauthorized + " answered 401 without WWW-Authenticate")));
        continue;
      }
      if (response.statusCode() == 401 || response.statusCode() == 403)
        throw new IllegalArgumentException(host + " refused to list the tags of " + repository + " with the"
            + " credentials of docker login for " + host + ": log in with credentials that can read it");
      if (response.statusCode() == 404)
        throw new IllegalArgumentException("No repository " + host + "/" + repository
            + ", or it is private and docker login has no credentials for " + host + " that can read it");
      if (response.statusCode() != 200)
        throw new IllegalStateException("GET " + uri + " answered " + response.statusCode() + ": " + response.body());
      JsonNode names = JSON.readTree(response.body()).path("tags");
      names.forEach(name -> tags.add(name.asString()));
      URI current = uri;
      uri = response.headers().firstValue("Link").flatMap(OciRegistry::next).map(current::resolve).orElse(null);
    }
    return tags;
  }

  /// The `Authorization` to read the repository with, as the challenge of the registry asks: a bearer token, or the
  /// user name and password of `docker login`
  private String authorization(String repository, String challenge) {
    if (challenge.regionMatches(true, 0, "Basic", 0, 5)) {
      Credential credential = credentials.get().filter(c -> !c.isIdentityToken()).orElseThrow(() ->
          new IllegalArgumentException(host + " asks for a user name and password to read " + repository
              + ", which docker login has none of: log in with docker login " + host));
      return credential.basic();
    }
    if (challenge.regionMatches(true, 0, "Bearer ", 0, 7))
      return "Bearer " + token(repository, challenge);
    throw new IllegalStateException(host + " asks for an authentication other than a bearer token or Basic: "
        + challenge);
  }

  /// A token to pull from the repository, from the token endpoint the challenge names, with the credentials if there
  /// are any, or else anonymously, also when the credentials are refused. A user name and password are sent to the
  /// endpoint with Basic authentication, and an identity token as a refresh token, as Docker does.
  private String token(String repository, String challenge) {
    Map<String, String> parameters = challenge(challenge);
    String realm = parameters.get("realm");
    if (realm == null)
      throw new IllegalStateException(host + " names no token endpoint in its challenge: " + challenge);
    String scope = "repository:" + repository + ":pull";
    StringBuilder query = new StringBuilder();
    if (parameters.containsKey("service"))
      query.append("service=").append(URLEncoder.encode(parameters.get("service"), UTF_8)).append('&');
    query.append("scope=").append(URLEncoder.encode(scope, UTF_8));
    URI uri = URI.create(realm + (realm.contains("?") ? "&" : "?") + query);
    Optional<Credential> credential = credentials.get();
    HttpResponse<String> response = null;
    if (credential.isPresent()) {
      response = credential.get().isIdentityToken()
          ? post(URI.create(realm), query + "&grant_type=refresh_token&client_id=deploy-azure&refresh_token="
              + URLEncoder.encode(credential.get().secret(), UTF_8))
          : get(uri, credential.get().basic());
      if (response.statusCode() != 200)
        System.err.println("The token endpoint of " + host + " refused the credentials of docker login ("
            + response.statusCode() + "), trying without");
    }
    if (response == null || response.statusCode() != 200)
      response = get(uri, null);
    if (response.statusCode() == 401 || response.statusCode() == 403)
      throw new IllegalArgumentException(host + " lets no one read " + repository + " without credentials:"
          + " it is private, or there is no such repository. Log in with docker login " + host + " to read a"
          + " private repository.");
    if (response.statusCode() != 200)
      throw new IllegalStateException("GET " + uri + " answered " + response.statusCode() + ": " + response.body());
    JsonNode body = JSON.readTree(response.body());
    JsonNode token = body.hasNonNull("token") ? body.get("token") : body.get("access_token");
    if (token == null)
      throw new IllegalStateException("The token endpoint of " + host + " gave no token");
    return token.asString();
  }

  private HttpResponse<String> get(URI uri, String authorization) {
    var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).GET();
    if (authorization != null)
      request.header("Authorization", authorization);
    return send(request.build());
  }

  private HttpResponse<String> post(URI uri, String form) {
    return send(HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(60))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(form))
        .build());
  }

  private HttpResponse<String> send(HttpRequest request) {
    try {
      return http.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (IOException e) {
      throw new UncheckedIOException(request.method() + " " + request.uri() + " failed", e);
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
  /// or those of the helper in `credsStore`, the first there are. Docker Hub's are under its own key, as `docker login`
  /// stores them. An entry of `auths` with an `identitytoken`, as `az acr login` stores, gives that token.
  ///
  /// @param registry the host of the registry as it is given in a reference, such as `ghcr.io`
  /// @param helper runs `docker-credential-<helper> get` for the registry, giving its output, or nothing if it fails
  static Optional<Credential> dockerCredentials(String registry, Optional<JsonNode> config, HelperRunner helper) {
    if (config.isEmpty())
      return Optional.empty();
    JsonNode root = config.get();
    boolean dockerHub = registry.equals(DOCKER_HUB) || registry.equals("index.docker.io");
    String key = dockerHub ? DOCKER_HUB_KEY : registry;
    String hostHelper = root.path("credHelpers").path(dockerHub ? DOCKER_HUB : registry).asString("");
    if (hostHelper.isEmpty())
      hostHelper = root.path("credHelpers").path(key).asString("");
    if (!hostHelper.isEmpty())
      return helper(helper, hostHelper, key);
    JsonNode auths = root.path("auths");
    for (String name : dockerHub ? List.of(DOCKER_HUB_KEY, DOCKER_HUB, "index.docker.io")
        : List.of(registry, "https://" + registry, "http://" + registry)) {
      String identityToken = auths.path(name).path("identitytoken").asString("");
      if (!identityToken.isEmpty())
        return Optional.of(Credential.identityToken(identityToken));
      String auth = auths.path(name).path("auth").asString("");
      if (!auth.isEmpty()) {
        String userPassword = new String(Base64.getDecoder().decode(auth), UTF_8);
        int colon = userPassword.indexOf(':');
        if (colon > 0)
          return Optional.of(new Credential(userPassword.substring(0, colon), userPassword.substring(colon + 1)));
      }
    }
    String store = root.path("credsStore").asString("");
    if (!store.isEmpty())
      return helper(helper, store, key);
    return Optional.empty();
  }

  private static Optional<Credential> helper(HelperRunner helper, String name, String registry) {
    return helper.get(name, registry).flatMap(output -> {
      JsonNode credentials = JSON.readTree(output);
      String user = credentials.path("Username").asString("");
      String secret = credentials.path("Secret").asString("");
      return user.isEmpty() || secret.isEmpty() ? Optional.empty() : Optional.of(new Credential(user, secret));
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
