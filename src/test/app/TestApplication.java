import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;

/// The application the tests deploy locally, which does what deploy-azure requires of an application without a
/// database, as the README describes in "What an application has to do", and nothing more: it serves HTTP on the port
/// in `PORT`, and `GET /` answers with a greeting and writes a line for monitoring.
///
/// It has no database, as the tests check what the deployment does with the image, which is the same with a database
/// or without, and the database of a local test is unlike the one in Azure, which the application logs in to with a
/// managed identity.
///
/// It is built to a native image linked with glibc, as the apps of the backend project are (see `Dockerfile`).
public class TestApplication {

  private static final String GREETING = "Hello from the test application";

  public static void main(String[] args) throws Exception {
    if (args.length != 0) {
      System.err.println("Usage: test-application");
      System.exit(2);
    }
    int port = Integer.parseInt(required("PORT"));
    HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", exchange -> {
      if (!exchange.getRequestURI().getPath().equals("/")) {
        respond(exchange, 404, "Not found");
        return;
      }
      event(UUID.randomUUID(), "Greeting read", exchange.getRequestHeaders().getFirst("X-Correlation-Id"));
      respond(exchange, 200, GREETING);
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

  private static String required(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank())
      throw new IllegalStateException(name + " is not set");
    return value;
  }

}
