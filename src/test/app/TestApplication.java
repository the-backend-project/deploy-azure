import com.microsoft.sqlserver.jdbc.SQLServerDataSource;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;

/// The application the tests deploy locally, which does what deploy-azure requires of an application, as the README
/// describes in "What an application has to do", and nothing more:
///
/// - With the argument `migrate`, it is the migrate admin process: it creates its schema and a table with a greeting,
///   grants the role in `DATABASE_ROLE` access to the schema, and exits.
/// - Without arguments, it serves HTTP on the port in `PORT`. `GET /` reads the greeting from the table and writes a
///   line for monitoring.
///
/// It reads its database from the `DATABASE_*` variables, and logs in with `DATABASE_USER` and `DATABASE_PASSWORD`, as
/// the tests do. In Azure the deployment sets `DATABASE_AUTHENTICATION` to `ActiveDirectoryManagedIdentity` instead,
/// which this application doesn't support, so it isn't deployed to Azure.
///
/// It is built to a native image linked with glibc, as the apps of the backend project are (see `Dockerfile`).
public class TestApplication {

  private static final String TABLE = "Greeting";

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && args[0].equals("migrate")) {
      migrate();
    } else if (args.length == 0) {
      serve();
    } else {
      System.err.println("Usage: test-application [migrate]");
      System.exit(2);
    }
  }

  private static void migrate() throws SQLException {
    String schema = schema();
    String role = required("DATABASE_ROLE");
    try (Connection connection = dataSource().getConnection(); Statement statement = connection.createStatement()) {
      // CREATE SCHEMA must be the only statement of its batch, which EXEC gives it. The user creating the schema owns
      // it, which lets it create tables in it and grant access to it.
      statement.execute("IF SCHEMA_ID('" + schema + "') IS NULL EXEC ('CREATE SCHEMA [" + schema + "]')");
      statement.execute("IF OBJECT_ID('[" + schema + "].[" + TABLE + "]') IS NULL"
          + " CREATE TABLE [" + schema + "].[" + TABLE + "] (id INT PRIMARY KEY, text NVARCHAR(100) NOT NULL)");
      statement.execute("IF NOT EXISTS (SELECT 1 FROM [" + schema + "].[" + TABLE + "] WHERE id = 1)"
          + " INSERT INTO [" + schema + "].[" + TABLE + "] (id, text) VALUES (1, N'Hello from the database')");
      statement.execute("GRANT SELECT ON SCHEMA::[" + schema + "] TO [" + role + "]");
    }
    System.out.println("Migrated the schema " + schema + ", granting " + role + " access to it");
  }

  private static void serve() throws IOException {
    int port = Integer.parseInt(required("PORT"));
    SQLServerDataSource dataSource = dataSource();
    String schema = schema();
    HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", exchange -> {
      if (!exchange.getRequestURI().getPath().equals("/")) {
        respond(exchange, 404, "Not found");
        return;
      }
      String query = "SELECT text FROM [" + schema + "].[" + TABLE + "] WHERE id = 1";
      try (Connection connection = dataSource.getConnection();
           Statement statement = connection.createStatement();
           ResultSet result = statement.executeQuery(query)) {
        String text = result.next() ? result.getString(1) : "";
        UUID id = UUID.randomUUID();
        event(id, "Greeting read", exchange.getRequestHeaders().getFirst("X-Correlation-Id"));
        respond(exchange, 200, text);
      } catch (SQLException e) {
        System.out.println("Reading the greeting failed: " + e);
        respond(exchange, 500, "Reading the greeting failed");
      }
    });
    server.start();
    System.out.println("Listening on port " + port);
  }

  /// A line for monitoring, in the format the README describes, of an event of severity `INFO`, which the alerts
  /// don't count
  private static void event(UUID entityId, String eventType, String correlationId) {
    String id = correlationId == null ? "TEST-" + UUID.randomUUID() : correlationId;
    System.out.println("{\"time\":" + json(Instant.now().toString())
        + ",\"severity\":\"INFO\""
        + ",\"message\":" + json(eventType + " on Greeting " + entityId)
        + ",\"entityType\":\"Greeting\""
        + ",\"entityId\":" + json(entityId.toString())
        + ",\"eventNumber\":1"
        + ",\"eventType\":" + json(eventType)
        + ",\"correlationId\":" + json(id)
        + "}");
  }

  private static String json(String value) {
    StringBuilder s = new StringBuilder("\"");
    for (char c : value.toCharArray()) {
      switch (c) {
        case '"' -> s.append("\\\"");
        case '\\' -> s.append("\\\\");
        default -> {
          if (c < 0x20)
            s.append(String.format("\\u%04x", (int) c));
          else
            s.append(c);
        }
      }
    }
    return s.append('"').toString();
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  private static SQLServerDataSource dataSource() {
    SQLServerDataSource dataSource = new SQLServerDataSource();
    dataSource.setServerName(required("DATABASE_HOST"));
    String port = System.getenv("DATABASE_PORT");
    if (port != null && !port.isBlank())
      dataSource.setPortNumber(Integer.parseInt(port));
    dataSource.setDatabaseName(required("DATABASE_NAME"));
    dataSource.setUser(required("DATABASE_USER"));
    dataSource.setPassword(required("DATABASE_PASSWORD"));
    dataSource.setTrustServerCertificate(Boolean.parseBoolean(System.getenv("DATABASE_TRUST_SERVER_CERTIFICATE")));
    return dataSource;
  }

  private static String schema() {
    String schema = System.getenv("DATABASE_SCHEMA");
    return schema == null || schema.isBlank() ? "test_application" : schema;
  }

  private static String required(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank())
      throw new IllegalStateException(name + " is not set");
    return value;
  }

}
