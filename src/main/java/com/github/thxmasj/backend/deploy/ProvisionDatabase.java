package com.github.thxmasj.backend.deploy;

import com.microsoft.sqlserver.jdbc.SQLServerDataSource;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Provisions the database for the application: a contained database user for the managed identity the application
/// logs in with, the role which the migrate admin process grants access to the schema, and a contained database user
/// for the managed identity the migrate admin process logs in with. It can be run any number of times.
///
/// It runs in Azure, in a function app of its own for each application, which has the user-assigned managed identity
/// that is the server's Microsoft Entra administrator, see [SqlDatabase]. As the database may only be reached from the
/// virtual network, the deploying machine doesn't connect to it, but calls the function app, as it does that of the
/// migrate admin process. [#main(String[])] serves HTTP as an Azure Functions custom handler: a `POST` to
/// [#ROUTE] provisions the database with an access token of the administrator, and answers with what it did, and with
/// the exit status, 0 or 1, in the header [#EXIT_STATUS_HEADER]. What it provisions is given in its environment, the
/// app settings of its function app. The function app runs a native executable of this class, built by
/// `provision/Dockerfile` into an image that a release publishes, see [FunctionsAppArgs.Database#provisionImage()].
///
/// The image is built from this file alone, so it uses nothing but the JDK and mssql-jdbc.
///
/// The database may be shared with other applications, so the users are named after the application, and provisioning
/// changes only the application's users, role and schema, `DATABASE_SCHEMA`. The migrate admin process may create
/// schemas and tables, and nothing else. It owns the schemas it creates, which lets it create tables in them and grant
/// access to them.
///
/// Earlier versions of the deployment named the users `app` and `migrate`, which are renamed, and created the schema by
/// migrating as the administrator, so that `dbo` owns it, which is then transferred to the migrate admin process.
///
/// This is the Azure counterpart of the `database/init-*.sql` of the apps, which provision a local database.
public final class ProvisionDatabase {

  // The users are created with the client id of their managed identity as SID, and TYPE = E for an Entra application,
  // as FROM EXTERNAL PROVIDER would look the identity up in Microsoft Graph, which the server is not allowed to. A user
  // of the identity with another name, of an earlier version, is renamed. A user of the name with another SID, e.g. of
  // an earlier managed identity, is created again. A migration user created again is renamed out of the way first, as a
  // user owning a schema can't be dropped, and dropped once the new user owns its schemas.
  private static final String SQL = """
      DECLARE @user sysname = ?, @clientId uniqueidentifier = ?, @role sysname = ?, @migrator sysname = ?,
          @migratorClientId uniqueidentifier = ?, @schema sysname = ?,
          @sql nvarchar(max), @sid varbinary(16), @name sysname, @owned sysname
      SET @sid = CONVERT(varbinary(16), @clientId)
      IF EXISTS (SELECT 1 FROM sys.database_principals WHERE name = @user AND sid <> @sid)
      BEGIN
          SET @sql = N'DROP USER ' + QUOTENAME(@user)
          EXEC (@sql)
      END
      SET @name = (SELECT name FROM sys.database_principals WHERE sid = @sid)
      IF @name IS NULL
      BEGIN
          SET @sql = N'CREATE USER ' + QUOTENAME(@user) + N' WITH SID = ' + CONVERT(nvarchar(34), @sid, 1) + N', TYPE = E'
          EXEC (@sql)
      END
      ELSE IF @name <> @user
      BEGIN
          SET @sql = N'ALTER USER ' + QUOTENAME(@name) + N' WITH NAME = ' + QUOTENAME(@user)
          EXEC (@sql)
      END
      IF DATABASE_PRINCIPAL_ID(@role) IS NULL
      BEGIN
          SET @sql = N'CREATE ROLE ' + QUOTENAME(@role)
          EXEC (@sql)
      END
      IF IS_ROLEMEMBER(@role, @user) = 0
      BEGIN
          SET @sql = N'ALTER ROLE ' + QUOTENAME(@role) + N' ADD MEMBER ' + QUOTENAME(@user)
          EXEC (@sql)
      END
      SET @sid = CONVERT(varbinary(16), @migratorClientId)
      IF EXISTS (SELECT 1 FROM sys.database_principals WHERE name = @migrator AND sid <> @sid)
      BEGIN
          SET @sql = N'ALTER USER ' + QUOTENAME(@migrator) + N' WITH NAME = '
              + QUOTENAME(@migrator + N'-replaced-' + CONVERT(nvarchar(36), NEWID()))
          EXEC (@sql)
      END
      SET @name = (SELECT name FROM sys.database_principals WHERE sid = @sid)
      IF @name IS NULL
      BEGIN
          SET @sql = N'CREATE USER ' + QUOTENAME(@migrator) + N' WITH SID = ' + CONVERT(nvarchar(34), @sid, 1) + N', TYPE = E'
          EXEC (@sql)
      END
      ELSE IF @name <> @migrator
      BEGIN
          SET @sql = N'ALTER USER ' + QUOTENAME(@name) + N' WITH NAME = ' + QUOTENAME(@migrator)
          EXEC (@sql)
      END
      SET @sql = N'GRANT CREATE SCHEMA, CREATE TABLE TO ' + QUOTENAME(@migrator)
      EXEC (@sql)
      WHILE 1 = 1
      BEGIN
          SET @name = (SELECT TOP 1 name FROM sys.database_principals
              WHERE LEFT(name, LEN(@migrator) + 10) = @migrator + N'-replaced-' AND type = 'E')
          IF @name IS NULL BREAK
          WHILE 1 = 1
          BEGIN
              SET @owned = (SELECT TOP 1 name FROM sys.schemas WHERE principal_id = DATABASE_PRINCIPAL_ID(@name))
              IF @owned IS NULL BREAK
              SET @sql = N'ALTER AUTHORIZATION ON SCHEMA::' + QUOTENAME(@owned) + N' TO ' + QUOTENAME(@migrator)
              EXEC (@sql)
          END
          SET @sql = N'DROP USER ' + QUOTENAME(@name)
          EXEC (@sql)
      END
      IF @schema <> N'dbo' AND (SELECT principal_id FROM sys.schemas WHERE name = @schema) = DATABASE_PRINCIPAL_ID(N'dbo')
      BEGIN
          SET @sql = N'ALTER AUTHORIZATION ON SCHEMA::' + QUOTENAME(@schema) + N' TO ' + QUOTENAME(@migrator)
          EXEC (@sql)
      END
      """;

  /// The path of the function provisioning the database, which requires a function key
  static final String ROUTE = "provision";
  /// The response header with the exit status of provisioning, 0 if it succeeded and 1 if it failed
  static final String EXIT_STATUS_HEADER = "X-Exit-Status";
  /// Azure SQL, which the access token is for
  private static final String RESOURCE = "https://database.windows.net/";
  private static final Pattern ACCESS_TOKEN = Pattern.compile("\"access_token\"\\s*:\\s*\"([^\"]+)\"");

  private ProvisionDatabase() {}

  /// Serves the function on the port of the custom handler, given in `PORT`, until stopped
  public static void main(String[] args) throws IOException {
    serve(Integer.parseInt(required(System.getenv(), "PORT")), System.getenv());
  }

  /// Serves the function on the port, provisioning the database given in the environment
  static HttpServer serve(int port, Map<String, String> env) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
        if (!exchange.getRequestURI().getPath().equals("/" + ROUTE)) {
          respond(exchange, 404, null, "Not found\n");
        } else if (!exchange.getRequestMethod().equals("POST")) {
          exchange.getResponseHeaders().set("Allow", "POST");
          respond(exchange, 405, null, "Method not allowed\n");
        } else {
          String result;
          int status;
          try {
            result = provision(env, accessToken(env));
            status = 0;
          } catch (Exception e) {
            result = "Provisioning failed: " + e;
            status = 1;
          }
          // The host collects what the custom handler writes as traces in Application Insights
          System.out.println(result);
          respond(exchange, 200, status, result + "\n");
        }
      }
    });
    server.start();
    System.out.println("Provisioning the database on port " + port);
    return server;
  }

  private static void respond(HttpExchange exchange, int code, Integer exitStatus, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
    if (exitStatus != null)
      exchange.getResponseHeaders().set(EXIT_STATUS_HEADER, exitStatus.toString());
    exchange.sendResponseHeaders(code, bytes.length);
    exchange.getResponseBody().write(bytes);
  }

  /// An access token for Azure SQL of the user-assigned managed identity `DATABASE_ADMINISTRATOR_CLIENT_ID`, from the
  /// endpoint Azure Functions gives the function app in `IDENTITY_ENDPOINT` and `IDENTITY_HEADER`. The token is asked
  /// for each time, as it is valid for about an hour, and provisioning is rare.
  static String accessToken(Map<String, String> env) throws IOException, InterruptedException {
    URI uri = URI.create(required(env, "IDENTITY_ENDPOINT") + "?api-version=2019-08-01&resource="
        + URLEncoder.encode(RESOURCE, StandardCharsets.UTF_8) + "&client_id="
        + URLEncoder.encode(required(env, "DATABASE_ADMINISTRATOR_CLIENT_ID"), StandardCharsets.UTF_8));
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = client.send(HttpRequest.newBuilder(uri)
          .header("X-IDENTITY-HEADER", required(env, "IDENTITY_HEADER"))
          .timeout(Duration.ofSeconds(30))
          .build(), HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200)
        throw new IOException("The identity endpoint answered " + response.statusCode() + ": " + response.body());
      return accessTokenOf(response.body());
    }
  }

  /// The access token in a response of the identity endpoint, which is JSON
  static String accessTokenOf(String response) throws IOException {
    Matcher matcher = ACCESS_TOKEN.matcher(response);
    if (!matcher.find())
      throw new IOException("The identity endpoint answered without an access token");
    return matcher.group(1);
  }

  /// Provisions the database given in the environment, logging in with the access token
  ///
  /// @return what was provisioned
  static String provision(Map<String, String> env, String accessToken) throws SQLException {
    SQLServerDataSource ds = new SQLServerDataSource();
    ds.setServerName(required(env, "DATABASE_HOST"));
    ds.setDatabaseName(required(env, "DATABASE_NAME"));
    ds.setAccessToken(accessToken);
    ds.setEncrypt("true");
    ds.setHostNameInCertificate("*.database.windows.net");
    // A serverless database may be paused, and takes up to a minute to resume
    ds.setLoginTimeout(120);
    String user = required(env, "DATABASE_USER");
    String role = required(env, "DATABASE_ROLE");
    String migrator = required(env, "DATABASE_MIGRATION_USER");
    String schema = required(env, "DATABASE_SCHEMA");
    try (Connection connection = ds.getConnection(); PreparedStatement statement = connection.prepareStatement(SQL)) {
      statement.setString(1, user);
      statement.setString(2, required(env, "DATABASE_CLIENT_ID"));
      statement.setString(3, role);
      statement.setString(4, migrator);
      statement.setString(5, required(env, "DATABASE_MIGRATION_CLIENT_ID"));
      statement.setString(6, schema);
      statement.execute();
    }
    return "Provisioned user " + user + " with role " + role + ", and user " + migrator + " for migrations of schema "
        + schema;
  }

  private static String required(Map<String, String> env, String name) {
    String value = env.get(name);
    if (value == null || value.isBlank())
      throw new IllegalArgumentException("Environment variable " + name + " is required");
    return value;
  }

}
