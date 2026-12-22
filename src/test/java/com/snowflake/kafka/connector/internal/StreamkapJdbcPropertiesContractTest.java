package com.snowflake.kafka.connector.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.snowflake.kafka.connector.SnowflakeSinkConnectorConfig;
import com.snowflake.kafka.connector.Utils;
import com.snowflake.kafka.connector.internal.streaming.IngestionMethodConfig;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** STR-5206: the exact JDBC properties the connector hands the driver, per config shape. Expected maps are the base branch (JDBC 3.28.0) output for the same input plus ocspFailOpen=true, which JDBC 4.4 needs to keep fail-open OCSP checks; any other added, dropped or changed key is a behavior change. On the base branch only the ocspFailOpen entries fail. */
public class StreamkapJdbcPropertiesContractTest {

  private static KeyPair keyPair;

  @BeforeAll
  static void generateKey() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    keyPair = generator.generateKeyPair();
  }

  private static Map<String, String> config() {
    Map<String, String> config = new HashMap<>();
    config.put(Utils.NAME, "str5206_properties_contract");
    config.put(Utils.SF_URL, "https://acct.snowflakecomputing.com:443");
    config.put(Utils.SF_USER, "kafka_user");
    config.put(
        Utils.SF_PRIVATE_KEY,
        Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
    config.put(Utils.SF_DATABASE, "DB");
    config.put(Utils.SF_SCHEMA, "SCHEMA");
    return config;
  }

  private static Map<String, String> baseExpected() {
    Map<String, String> expected = new TreeMap<>();
    expected.put("db", "DB");
    expected.put("schema", "SCHEMA");
    expected.put("user", "kafka_user");
    expected.put("authenticator", "snowflake_jwt");
    expected.put("ssl", "on");
    expected.put("client_session_keep_alive", "true");
    expected.put("JDBC_QUERY_RESULT_FORMAT", "json");
    expected.put("allowUnderscoresInHost", "true");
    expected.put("application", "JDBC_Streamkap_Snowpipe_Streaming");
    expected.put("ocspFailOpen", "true");
    return expected;
  }

  private static JdbcProperties build(Map<String, String> config) {
    IngestionMethodConfig method = IngestionMethodConfig.determineIngestionMethod(config);
    return JdbcProperties.create(
        InternalUtils.createProperties(config, new SnowflakeURL(config.get(Utils.SF_URL)), method),
        InternalUtils.generateProxyParametersIfRequired(config),
        InternalUtils.parseJdbcPropertiesMap(config));
  }

  /** String view of the properties; the private key is checked against the configured key. */
  private static Map<String, String> normalized(Properties properties) {
    Map<String, String> view = new TreeMap<>();
    properties.forEach(
        (k, v) -> {
          if ("privateKey".equals(String.valueOf(k))) {
            assertInstanceOf(PrivateKey.class, v);
            assertArrayEquals(keyPair.getPrivate().getEncoded(), ((PrivateKey) v).getEncoded());
          } else {
            view.put(String.valueOf(k), String.valueOf(v));
          }
        });
    return view;
  }

  @Test
  void snowpipe_keyPair() {
    JdbcProperties properties = build(config());

    assertEquals(baseExpected(), normalized(properties.getProperties()));
    assertEquals(new Properties(), properties.getProxyProperties());
  }

  @Test
  void factoryBuilder_matchesTheSameComposition() {
    // SnowflakeConnectionServiceFactory is what production calls; it must not add anything else
    Properties fromFactory =
        SnowflakeConnectionServiceFactory.builder().setProperties(config()).getProperties();

    assertEquals(baseExpected(), normalized(fromFactory));
  }

  @Test
  void streaming_withRoleAndWarehouse() {
    Map<String, String> config = config();
    config.put(SnowflakeSinkConnectorConfig.INGESTION_METHOD_OPT, "SNOWPIPE_STREAMING");
    config.put(Utils.SF_ROLE, "KAFKA_ROLE");
    config.put(Utils.SF_WAREHOUSE, "WH");

    Map<String, String> expected = baseExpected();
    // the role key is the driver's SFSessionProperty.ROLE enum; the driver reads its name
    expected.put("ROLE", "KAFKA_ROLE");
    expected.put("warehouse", "WH");
    assertEquals(expected, normalized(build(config).getProperties()));
  }

  @Test
  void plainHttpUrl_turnsSslOff() {
    Map<String, String> config = config();
    config.put(Utils.SF_URL, "http://acct.snowflakecomputing.com:8080");

    Map<String, String> expected = baseExpected();
    expected.put("ssl", "off");
    assertEquals(expected, normalized(build(config).getProperties()));
  }

  @Test
  void proxy_isInTheConnectionAndProxyPropertiesUnchanged() {
    Map<String, String> config = config();
    config.put(SnowflakeSinkConnectorConfig.JVM_PROXY_HOST, "proxy.internal");
    config.put(SnowflakeSinkConnectorConfig.JVM_PROXY_PORT, "3128");
    config.put(SnowflakeSinkConnectorConfig.JVM_PROXY_USERNAME, "proxy_user");
    config.put(SnowflakeSinkConnectorConfig.JVM_PROXY_PASSWORD, "proxy_password");

    JdbcProperties properties = build(config);

    Map<String, String> proxy = new TreeMap<>();
    proxy.put("useProxy", "true");
    proxy.put("proxyHost", "proxy.internal");
    proxy.put("proxyPort", "3128");
    proxy.put("proxyUser", "proxy_user");
    proxy.put("proxyPassword", "proxy_password");
    // no nonProxyHosts: the empty-value workaround is only for the internal stage's copy
    assertEquals(proxy, normalized(properties.getProxyProperties()));
    Map<String, String> expected = baseExpected();
    expected.putAll(proxy);
    assertEquals(expected, normalized(properties.getProperties()));
  }

  @Test
  void proxyWithNonProxyHosts() {
    Map<String, String> config = config();
    config.put(SnowflakeSinkConnectorConfig.JVM_PROXY_HOST, "proxy.internal");
    config.put(SnowflakeSinkConnectorConfig.JVM_PROXY_PORT, "3128");
    config.put(SnowflakeSinkConnectorConfig.JVM_NON_PROXY_HOSTS, "*.internal|localhost");

    Map<String, String> expected = baseExpected();
    expected.put("useProxy", "true");
    expected.put("proxyHost", "proxy.internal");
    expected.put("proxyPort", "3128");
    expected.put("nonProxyHosts", "*.internal|localhost");
    assertEquals(expected, normalized(build(config).getProperties()));
  }

  @Test
  void jdbcMap_addsItsKeysAndKeepsTheStreamkapDefaults() {
    Map<String, String> config = config();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "networkTimeout:100, tracing:INFO");

    Map<String, String> expected = baseExpected();
    expected.put("networkTimeout", "100");
    expected.put("tracing", "INFO");
    assertEquals(expected, normalized(build(config).getProperties()));
  }

  @Test
  void jdbcMapApplicationAndOcsp_replaceTheStreamkapDefaults() {
    Map<String, String> config = config();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "Application:Custom_App, OcspFailOpen:false");

    Map<String, String> expected = baseExpected();
    expected.remove("application");
    expected.remove("ocspFailOpen");
    expected.put("Application", "Custom_App");
    expected.put("OcspFailOpen", "false");
    assertEquals(expected, normalized(build(config).getProperties()));
  }

  @Test
  void jdbcMapOverridingAConnectionProperty_isRejected() {
    Map<String, String> config = config();
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "user:someone_else");

    SnowflakeKafkaConnectorException e =
        assertThrows(SnowflakeKafkaConnectorException.class, () -> build(config));
    assertEquals("0031", e.getCode());
  }
}
