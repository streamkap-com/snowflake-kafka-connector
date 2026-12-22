package com.snowflake.kafka.connector.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

/** Loopback stand-in for the Snowflake REST endpoints the JDBC driver calls (login, query, telemetry, session close, OAuth token); records every request so a test can assert what the real driver sent, without a Snowflake account. */
final class FakeSnowflakeServer implements AutoCloseable {

  static final String LOGIN_PATH = "/session/v1/login-request";
  static final String QUERY_PATH = "/queries/v1/query-request";
  static final String OAUTH_TOKEN_PATH = "/oauth/token-request";
  static final String TELEMETRY_PATH = "/telemetry/send";
  static final String OAUTH_ACCESS_TOKEN = "fake-oauth-access-token";
  static final int DESCRIBE_STATEMENT_TYPE_ID = 0x4000 + 0x500;
  private static final int SELECT_STATEMENT_TYPE_ID = 0x1000;
  private static final int DDL_STATEMENT_TYPE_ID = 0x6000;
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** One HTTP request as the server received it. */
  static final class Recorded {
    final String method;
    final URI uri;
    final String host;
    final String body;

    Recorded(String method, URI uri, String host, String body) {
      this.method = method;
      this.uri = uri;
      this.host = host;
      this.body = body;
    }

    String path() {
      return uri.getPath();
    }

    Map<String, String> query() {
      Map<String, String> params = new LinkedHashMap<>();
      String raw = uri.getRawQuery();
      if (raw == null) {
        return params;
      }
      for (String pair : raw.split("&")) {
        int eq = pair.indexOf('=');
        String key = eq < 0 ? pair : pair.substring(0, eq);
        String value = eq < 0 ? "" : pair.substring(eq + 1);
        params.put(
            URLDecoder.decode(key, StandardCharsets.UTF_8),
            URLDecoder.decode(value, StandardCharsets.UTF_8));
      }
      return params;
    }

    JsonNode json() {
      try {
        return MAPPER.readTree(body);
      } catch (IOException e) {
        throw new AssertionError("request body is not JSON: " + body, e);
      }
    }
  }

  private final HttpServer server;
  private final List<Recorded> requests = new CopyOnWriteArrayList<>();
  // SQL text prefix -> raw JSON response; unmatched CREATEs get a DDL result, other queries an empty SELECT
  private final Map<String, String> queryResponses = new ConcurrentHashMap<>();
  // HTTP status for login requests; anything but 200 is answered with a non-empty error body
  private volatile int loginStatus = 200;

  private FakeSnowflakeServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", this::handle);
    server.start();
  }

  static FakeSnowflakeServer start() throws IOException {
    return new FakeSnowflakeServer();
  }

  int port() {
    return server.getAddress().getPort();
  }

  /** The connector's snowflake.url.name for a plain-HTTP connection to this server. */
  String connectorUrl() {
    return "http://127.0.0.1:" + port();
  }

  List<Recorded> requests() {
    return new ArrayList<>(requests);
  }

  List<Recorded> requestsTo(String path) {
    return requests.stream().filter(r -> r.path().equals(path)).collect(Collectors.toList());
  }

  Recorded onlyLoginRequest() {
    List<Recorded> logins = requestsTo(LOGIN_PATH);
    if (logins.size() != 1) {
      throw new AssertionError("expected exactly one login request, got " + logins.size());
    }
    return logins.get(0);
  }

  List<String> queriesSent() {
    return requestsTo(QUERY_PATH).stream()
        .map(r -> r.json().path("sqlText").asText())
        .collect(Collectors.toList());
  }

  /** Answers every login with this HTTP status and a non-empty body (an empty body would let HttpClient release the connection by itself). */
  void failLoginsWith(int httpStatus) {
    loginStatus = httpStatus;
  }

  void acceptLogins() {
    loginStatus = 200;
  }

  void respondToQuery(String sqlPrefix, String responseJson) {
    queryResponses.put(sqlPrefix, responseJson);
  }

  /** A failed query the way Snowflake reports it: the vendor code in data.errorCode and code. */
  static String queryError(String code, String sqlState, String message) {
    return "{\"data\":{\"internalError\":false,\"errorCode\":\""
        + code
        + "\",\"age\":0,\"sqlState\":\""
        + sqlState
        + "\",\"queryId\":\"01b8f2a1-0000-0000-0000-00000000e001\",\"line\":-1,\"pos\":-1,"
        + "\"type\":\"COMPILATION\"},\"code\":\""
        + code
        + "\",\"message\":"
        + quote(message)
        + ",\"success\":false,\"headers\":null}";
  }

  /** A successful DESC: one text column, one row, DESCRIBE statement type. */
  static String describeResult() {
    return queryResult(DESCRIBE_STATEMENT_TYPE_ID, "[[\"ID\"]]");
  }

  private static String queryResult(int statementTypeId, String rowset) {
    return "{\"data\":{\"parameters\":[{\"name\":\"TIMEZONE\",\"value\":\"UTC\"}],"
        + "\"rowtype\":[{\"name\":\"name\",\"database\":\"\",\"schema\":\"\",\"table\":\"\","
        + "\"byteLength\":16777216,\"type\":\"text\",\"scale\":null,\"precision\":null,"
        + "\"nullable\":true,\"collation\":null,\"length\":16777216}],"
        + "\"rowset\":"
        + rowset
        + ",\"total\":1,\"returned\":1,"
        + "\"queryId\":\"01b8f2a1-0000-0000-0000-00000000e002\",\"databaseProvider\":null,"
        + "\"finalDatabaseName\":\"DB\",\"finalSchemaName\":\"SCHEMA\","
        + "\"finalWarehouseName\":\"WH\",\"finalRoleName\":\"ROLE\",\"numberOfBinds\":0,"
        + "\"arrayBindSupported\":false,\"statementTypeId\":"
        + statementTypeId
        + ",\"version\":1,\"sendResultTime\":1700000000000,\"queryResultFormat\":\"json\"},"
        + "\"code\":null,\"message\":null,\"success\":true}";
  }

  private static final String LOGIN_SUCCESS =
      "{\"data\":{\"masterToken\":\"fake-master-token\",\"token\":\"fake-session-token\","
          + "\"validityInSeconds\":3600,\"masterValidityInSeconds\":14400,"
          + "\"displayUserName\":\"USER\",\"serverVersion\":\"9.0.0\",\"firstLogin\":false,"
          + "\"remMeToken\":null,\"remMeValidityInSeconds\":0,\"healthCheckInterval\":0,"
          + "\"newClientForUpgrade\":null,\"sessionId\":1234567890,"
          + "\"parameters\":[{\"name\":\"AUTOCOMMIT\",\"value\":true},"
          + "{\"name\":\"CLIENT_TELEMETRY_ENABLED\",\"value\":true},"
          + "{\"name\":\"TIMEZONE\",\"value\":\"UTC\"}],"
          + "\"sessionInfo\":{\"databaseName\":\"DB\",\"schemaName\":\"SCHEMA\","
          + "\"warehouseName\":\"WH\",\"roleName\":\"ROLE\"},\"idToken\":null,"
          + "\"idTokenValidityInSeconds\":0,\"responseData\":null,\"mfaToken\":null,"
          + "\"mfaTokenValidityInSeconds\":0},\"code\":null,\"message\":null,\"success\":true}";

  private static final String OK = "{\"data\":null,\"code\":null,\"message\":null,\"success\":true}";

  private void handle(HttpExchange exchange) throws IOException {
    try {
      byte[] raw;
      try (InputStream in = exchange.getRequestBody()) {
        raw = in.readAllBytes();
      }
      String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
      String body =
          "gzip".equalsIgnoreCase(encoding)
              ? new String(
                  new GZIPInputStream(new ByteArrayInputStream(raw)).readAllBytes(),
                  StandardCharsets.UTF_8)
              : new String(raw, StandardCharsets.UTF_8);
      Recorded recorded =
          new Recorded(
              exchange.getRequestMethod(),
              exchange.getRequestURI(),
              exchange.getRequestHeaders().getFirst("Host"),
              body);
      requests.add(recorded);

      String response;
      String path = recorded.path();
      int status = loginStatus;
      if (LOGIN_PATH.equals(path) && status != 200) {
        byte[] error = "<html><body>Service Unavailable</body></html>".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/html");
        exchange.sendResponseHeaders(status, error.length);
        try (OutputStream out = exchange.getResponseBody()) {
          out.write(error);
        }
        return;
      }
      if (LOGIN_PATH.equals(path)) {
        response = LOGIN_SUCCESS;
      } else if (QUERY_PATH.equals(path)) {
        String sql = recorded.json().path("sqlText").asText();
        response =
            queryResponses.entrySet().stream()
                .filter(e -> sql.startsWith(e.getKey()))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(
                    sql.regionMatches(true, 0, "CREATE", 0, 6)
                        ? queryResult(DDL_STATEMENT_TYPE_ID, "[[\"Statement executed successfully.\"]]")
                        : queryResult(SELECT_STATEMENT_TYPE_ID, "[]"));
      } else if (OAUTH_TOKEN_PATH.equals(path)) {
        response =
            "{\"access_token\":\""
                + OAUTH_ACCESS_TOKEN
                + "\",\"token_type\":\"Bearer\",\"expires_in\":600}";
      } else {
        response = OK;
      }
      byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, bytes.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(bytes);
      }
    } finally {
      exchange.close();
    }
  }

  private static String quote(String s) {
    try {
      return MAPPER.writeValueAsString(s);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
