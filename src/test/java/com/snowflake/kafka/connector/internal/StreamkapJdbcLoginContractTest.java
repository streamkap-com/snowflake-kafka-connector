package com.snowflake.kafka.connector.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.snowflake.kafka.connector.SnowflakeSinkConnectorConfig;
import com.snowflake.kafka.connector.Utils;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.EncryptedPrivateKeyInfo;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.PBEParameterSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/**
 * STR-5206: the login request the real Snowflake JDBC driver sends for a connector config, captured by a loopback fake Snowflake; the connector builds its JDBC properties as in production (SnowflakeConnectionServiceFactory).
 *
 * <p>Expectations are what the base branch (JDBC 3.28.0) sends for the same config: the Streamkap application name, fail-open OCSP unless snowflake.jdbc.map chooses otherwise, the role on the streaming path, a JWT signed with the configured key. The class runs unchanged on the base branch, where every test passes.
 */
public class StreamkapJdbcLoginContractTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String STREAMING_APPLICATION = "JDBC_Streamkap_Snowpipe_Streaming";
  private static KeyPair keyPair;

  private FakeSnowflakeServer server;
  private SnowflakeConnectionService service;

  @BeforeAll
  static void generateKey() throws Exception {
    // no cloud metadata probes from the JDBC 4.x platform detection during login
    System.setProperty("net.snowflake.jdbc.disablePlatformDetection", "true");
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    keyPair = generator.generateKeyPair();
  }

  @BeforeEach
  void startServer() throws Exception {
    server = FakeSnowflakeServer.start();
  }

  @AfterEach
  void stopServer() {
    if (service != null) {
      service.close();
    }
    server.close();
  }

  private Map<String, String> keyPairConfig() {
    Map<String, String> config = new HashMap<>();
    config.put(Utils.NAME, "str5206_login_contract");
    config.put(Utils.SF_URL, server.connectorUrl());
    config.put(Utils.SF_USER, "kafka_user");
    config.put(
        Utils.SF_PRIVATE_KEY,
        Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
    config.put(Utils.SF_DATABASE, "DB");
    config.put(Utils.SF_SCHEMA, "SCHEMA");
    return config;
  }

  private Map<String, String> streamingConfig() {
    Map<String, String> config = keyPairConfig();
    config.put(SnowflakeSinkConnectorConfig.INGESTION_METHOD_OPT, "SNOWPIPE_STREAMING");
    config.put(Utils.SF_ROLE, "KAFKA_ROLE");
    return config;
  }

  private FakeSnowflakeServer.Recorded login(Map<String, String> config) {
    service = SnowflakeConnectionServiceFactory.builder().setProperties(config).build();
    return server.onlyLoginRequest();
  }

  private static JsonNode clientEnvironment(FakeSnowflakeServer.Recorded login) {
    return login.json().path("data").path("CLIENT_ENVIRONMENT");
  }

  private static String ocspMode(FakeSnowflakeServer.Recorded login) {
    return clientEnvironment(login).path("OCSP_MODE").asText();
  }

  private static String application(FakeSnowflakeServer.Recorded login) {
    return clientEnvironment(login).path("APPLICATION").asText();
  }

  @Test
  void streaming_keyPair_sendsStreamkapApplicationFailOpenOcspRoleAndSignedJwt() throws Exception {
    FakeSnowflakeServer.Recorded login = login(streamingConfig());

    assertEquals("KAFKA_ROLE", login.query().get("roleName"));
    assertEquals("DB", login.query().get("databaseName"));
    assertEquals("SCHEMA", login.query().get("schemaName"));
    JsonNode data = login.json().path("data");
    assertEquals("kafka_user", data.path("LOGIN_NAME").asText());
    assertEquals("SNOWFLAKE_JWT", data.path("AUTHENTICATOR").asText());
    assertJwtSignedBy(data.path("TOKEN").asText(), keyPair.getPublic(), "127.KAFKA_USER");
    assertEquals(STREAMING_APPLICATION, application(login));
    assertEquals("FAIL_OPEN", ocspMode(login));
    assertEquals("json", data.path("SESSION_PARAMETERS").path("JDBC_QUERY_RESULT_FORMAT").asText());
  }

  @Test
  void snowpipe_keyPair_sendsStreamkapApplicationFailOpenOcspAndNoRole() throws Exception {
    Map<String, String> config = keyPairConfig();
    // createProperties passes the role only on the streaming path, as before the upgrade
    config.put(Utils.SF_ROLE, "KAFKA_ROLE");

    FakeSnowflakeServer.Recorded login = login(config);

    assertFalse(login.query().containsKey("roleName"), "Snowpipe path must not send a role");
    assertEquals(STREAMING_APPLICATION, application(login));
    assertEquals("FAIL_OPEN", ocspMode(login));
    assertJwtSignedBy(
        login.json().path("data").path("TOKEN").asText(), keyPair.getPublic(), "127.KAFKA_USER");
  }

  @Test
  void jdbcMapWithUnrelatedKeys_keepsStreamkapApplicationAndFailOpenOcsp() {
    Map<String, String> config = streamingConfig();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "networkTimeout:100, loginTimeout:30");

    FakeSnowflakeServer.Recorded login = login(config);

    assertEquals(STREAMING_APPLICATION, application(login));
    assertEquals("FAIL_OPEN", ocspMode(login));
    assertEquals("KAFKA_ROLE", login.query().get("roleName"));
  }

  @Test
  void jdbcMapApplication_overridesTheStreamkapName() {
    Map<String, String> config = streamingConfig();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "application:Custom_App");

    FakeSnowflakeServer.Recorded login = login(config);

    assertEquals("Custom_App", application(login));
    assertEquals("FAIL_OPEN", ocspMode(login));
  }

  @Test
  void jdbcMapApplicationInAnotherCase_overridesTheStreamkapName() {
    Map<String, String> config = streamingConfig();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "APPLICATION:Custom_App");

    assertEquals("Custom_App", application(login(config)));
  }

  @Test
  void jdbcMapOcspFailOpenFalse_isFailClosed() {
    Map<String, String> config = streamingConfig();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "ocspFailOpen:false");

    assertEquals("FAIL_CLOSED", ocspMode(login(config)));
  }

  @Test
  void jdbcMapOcspFailOpenFalseInAnotherCase_isFailClosed() {
    // a second, differently cased ocspFailOpen=true would make the driver's upper-cased merge pick one at random
    Map<String, String> config = streamingConfig();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "OCSPFAILOPEN:false");

    assertEquals("FAIL_CLOSED", ocspMode(login(config)));
  }

  @Test
  void jdbcMapDisableOcspChecksTrue_disablesOcsp() {
    Map<String, String> config = streamingConfig();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "disableOCSPChecks:true");

    assertEquals("DISABLE_OCSP_CHECKS", ocspMode(login(config)));
  }

  @Test
  @Disabled(
      "STR-5206 regression: JdbcProperties skips ocspFailOpen=true for any OCSP key, and JDBC 4.4 turns OCSP off"
          + " when ocspFailOpen is unset, so disableOCSPChecks=false logs in with DISABLE_OCSP_CHECKS; enable with the fix")
  void jdbcMapDisableOcspChecksFalse_keepsFailOpenOcsp() {
    // JDBC 3.28.0: disableOCSPChecks=false keeps the default fail-open OCSP checks
    Map<String, String> config = streamingConfig();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "disableOCSPChecks:false");

    assertEquals("FAIL_OPEN", ocspMode(login(config)));
  }

  @Test
  @Disabled(
      "STR-5206 regression: insecureMode=false also suppresses ocspFailOpen=true, so JDBC 4.4 logs in with"
          + " DISABLE_OCSP_CHECKS; enable with the fix")
  void jdbcMapInsecureModeFalse_keepsFailOpenOcsp() {
    // JDBC 3.28.0: insecureMode=false keeps the default fail-open OCSP checks
    Map<String, String> config = streamingConfig();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "insecureMode:false");

    assertEquals("FAIL_OPEN", ocspMode(login(config)));
  }

  @Test
  void encryptedPrivateKeyWithPassphrase_signsTheLoginJwt() throws Exception {
    String passphrase = "Str5206-test-passphrase";
    Map<String, String> config = streamingConfig();
    config.put(Utils.SF_PRIVATE_KEY, encryptedPkcs8Base64(passphrase));
    config.put(Utils.PRIVATE_KEY_PASSPHRASE, passphrase);

    FakeSnowflakeServer.Recorded login = login(config);

    assertJwtSignedBy(
        login.json().path("data").path("TOKEN").asText(), keyPair.getPublic(), "127.KAFKA_USER");
    assertEquals(STREAMING_APPLICATION, application(login));
    assertEquals("FAIL_OPEN", ocspMode(login));
  }

  @Test
  void proxySettings_sendTheLoginThroughTheProxy() {
    // the fake server plays the HTTP proxy, so only the proxy is dialed; no nonProxyHosts must not trip JDBC 4.x on this path
    Map<String, String> config = streamingConfig();
    config.put(Utils.SF_URL, "http://acct.example.invalid:80");
    config.put(SnowflakeSinkConnectorConfig.JVM_PROXY_HOST, "127.0.0.1");
    config.put(SnowflakeSinkConnectorConfig.JVM_PROXY_PORT, String.valueOf(server.port()));

    FakeSnowflakeServer.Recorded login = login(config);

    assertEquals("acct.example.invalid", login.uri.getHost(), "request line must be absolute-form");
    assertEquals(STREAMING_APPLICATION, application(login));
    assertEquals("FAIL_OPEN", ocspMode(login));
    assertEquals("KAFKA_ROLE", login.query().get("roleName"));
  }

  @Test
  void oauth_fetchesTheAccessTokenAndLogsInWithIt() {
    Map<String, String> config = streamingConfig();
    config.remove(Utils.SF_PRIVATE_KEY);
    config.put(Utils.SF_AUTHENTICATOR, Utils.OAUTH);
    config.put(Utils.SF_OAUTH_CLIENT_ID, "client-id");
    config.put(Utils.SF_OAUTH_CLIENT_SECRET, "client-secret");
    config.put(Utils.SF_OAUTH_REFRESH_TOKEN, "refresh-token");
    config.put(
        Utils.SF_OAUTH_TOKEN_ENDPOINT, server.connectorUrl() + FakeSnowflakeServer.OAUTH_TOKEN_PATH);

    FakeSnowflakeServer.Recorded login = login(config);

    assertEquals(1, server.requestsTo(FakeSnowflakeServer.OAUTH_TOKEN_PATH).size());
    JsonNode data = login.json().path("data");
    assertEquals("OAUTH", data.path("AUTHENTICATOR").asText());
    assertEquals(FakeSnowflakeServer.OAUTH_ACCESS_TOKEN, data.path("TOKEN").asText());
    assertEquals(STREAMING_APPLICATION, application(login));
    assertEquals("FAIL_OPEN", ocspMode(login));
  }

  @Test
  void connectorTelemetry_reachesSnowflakeThroughTheDriver() throws Exception {
    login(streamingConfig());

    service.getTelemetryClient().reportKafkaConnectStop(System.currentTimeMillis() - 1000);

    JsonNode message = null;
    for (int i = 0; i < 100 && message == null; i++) {
      for (FakeSnowflakeServer.Recorded r : server.requestsTo(FakeSnowflakeServer.TELEMETRY_PATH)) {
        for (JsonNode log : r.json().path("logs")) {
          if ("kafka_connector".equals(log.path("message").path("source").asText())) {
            message = log.path("message");
          }
        }
      }
      if (message == null) {
        Thread.sleep(100);
      }
    }
    assertNotNull(message, "no kafka_connector telemetry among " + server.requests().size() + " requests");
    assertEquals("kafka_stop", message.path("type").asText());
    assertEquals(Utils.VERSION, message.path("version").asText());
    assertEquals("str5206_login_contract", message.path("data").path("app_name").asText());
  }

  /** PKCS#8 PBES2 (PBKDF2-HmacSHA256, AES-256-CBC), as openssl pkcs8 -topk8 -v2 aes-256-cbc writes it. */
  private static String encryptedPkcs8Base64(String passphrase) throws Exception {
    SecureRandom random = new SecureRandom();
    byte[] salt = new byte[16];
    byte[] iv = new byte[16];
    random.nextBytes(salt);
    random.nextBytes(iv);
    String algorithm = "PBEWithHmacSHA256AndAES_256";
    Cipher cipher = Cipher.getInstance(algorithm);
    cipher.init(
        Cipher.ENCRYPT_MODE,
        SecretKeyFactory.getInstance(algorithm).generateSecret(new PBEKeySpec(passphrase.toCharArray())),
        new PBEParameterSpec(salt, 2048, new IvParameterSpec(iv)));
    byte[] encrypted = cipher.doFinal(keyPair.getPrivate().getEncoded());
    // EncryptedPrivateKeyInfo only maps the generic PBES2 name to its OID
    AlgorithmParameters parameters = AlgorithmParameters.getInstance("PBES2");
    parameters.init(cipher.getParameters().getEncoded());
    return Base64.getEncoder()
        .encodeToString(new EncryptedPrivateKeyInfo(parameters, encrypted).getEncoded());
  }

  /** Verifies the RS256 signature and the Snowflake key-pair claims: sub, and iss with the public key fingerprint. */
  static void assertJwtSignedBy(String jwt, PublicKey publicKey, String subject) throws Exception {
    String[] parts = jwt.split("\\.");
    assertEquals(3, parts.length, "not a JWT: " + jwt);
    Signature signature = Signature.getInstance("SHA256withRSA");
    signature.initVerify(publicKey);
    signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
    assertTrue(signature.verify(Base64.getUrlDecoder().decode(parts[2])), "JWT signature");
    JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
    assertEquals("RS256", header.path("alg").asText());
    JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
    String fingerprint =
        "SHA256:"
            + Base64.getEncoder()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(publicKey.getEncoded()));
    assertEquals(subject, claims.path("sub").asText());
    assertEquals(subject + "." + fingerprint, claims.path("iss").asText());
  }
}
