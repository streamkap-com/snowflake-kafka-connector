package com.snowflake.kafka.connector.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.snowflake.kafka.connector.SnowflakeSinkConnectorConfig;
import com.snowflake.kafka.connector.Utils;
import com.snowflake.kafka.connector.templating.StreamkapQueryTemplate;
import com.snowflake.kafka.connector.templating.StreamkapQueryTemplate.DynamicTableState;
import java.security.KeyPairGenerator;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.sink.SinkRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** STR-5160 (#56) on JDBC 4.x: the existence check classifies what the real driver throws for a Snowflake error response (loopback fake Snowflake), not a hand-built SQLException: "does not exist" (2003/2043) is MISSING, any other error UNKNOWN, a successful DESC EXISTS, and only MISSING runs the create script. */
public class StreamkapExistenceCheckJdbcDriverTest {

  private static final String TOPIC = "orders";
  private static final String DT = "DB.SCHEMA.ORDERS_DT";
  private static final String DESC = "DESC DYNAMIC TABLE " + DT;
  private static String privateKey;

  private FakeSnowflakeServer server;
  private SnowflakeConnectionService service;

  @BeforeAll
  static void generateKey() throws Exception {
    System.setProperty("net.snowflake.jdbc.disablePlatformDetection", "true");
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    privateKey =
        Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
  }

  @BeforeEach
  void connect() throws Exception {
    server = FakeSnowflakeServer.start();
    Map<String, String> config = new HashMap<>();
    config.put(Utils.NAME, "str5206_existence_check");
    config.put(Utils.SF_URL, server.connectorUrl());
    config.put(Utils.SF_USER, "kafka_user");
    config.put(Utils.SF_PRIVATE_KEY, privateKey);
    config.put(Utils.SF_DATABASE, "DB");
    config.put(Utils.SF_SCHEMA, "SCHEMA");
    config.put(SnowflakeSinkConnectorConfig.INGESTION_METHOD_OPT, "SNOWPIPE_STREAMING");
    config.put(Utils.SF_ROLE, "KAFKA_ROLE");
    service = SnowflakeConnectionServiceFactory.builder().setProperties(config).build();
  }

  @AfterEach
  void close() {
    service.close();
    server.close();
  }

  private DynamicTableState check() {
    return template(true).checkIfDynamicTableExists(DT, service);
  }

  private static StreamkapQueryTemplate template(boolean applyDynamicTableScript) {
    Map<String, String> config = new HashMap<>();
    config.put(SnowflakeSinkConnectorConfig.TOPICS, TOPIC);
    config.put(Utils.SF_WAREHOUSE, "WH");
    config.put(
        Utils.CREATE_SQL_EXECUTE_CONF,
        "CREATE OR REPLACE DYNAMIC TABLE {{table}}_DT TARGET_LAG='15 minutes'"
            + " WAREHOUSE={{warehouse}} AS SELECT * FROM {{table}}");
    config.put(Utils.SCHEMA_CHANGE_CHECK_MS, "1");
    config.put(Utils.APPLY_DYNAMIC_TABLE_SCRIPT_CONF, String.valueOf(applyDynamicTableScript));
    return StreamkapQueryTemplate.buildStreamkapQueryTemplateFromConfig(config);
  }

  @Test
  void doesNotExist2003FromTheDriver_isMissing() throws Exception {
    server.respondToQuery(
        DESC,
        FakeSnowflakeServer.queryError(
            "002003",
            "02000",
            "SQL compilation error:\nDynamic table '" + DT + "' does not exist or not authorized."));

    assertEquals(DynamicTableState.MISSING, check());
    assertEquals(2003, driverErrorCode(DESC));
  }

  @Test
  void doesNotExist2043FromTheDriver_isMissing() throws Exception {
    server.respondToQuery(
        DESC,
        FakeSnowflakeServer.queryError(
            "002043", "02000", "SQL compilation error:\nObject does not exist, or operation cannot be performed."));

    assertEquals(DynamicTableState.MISSING, check());
  }

  @Test
  void successfulDescribeFromTheDriver_exists() {
    server.respondToQuery(DESC, FakeSnowflakeServer.describeResult());

    assertEquals(DynamicTableState.EXISTS, check());
  }

  @Test
  void otherCompilationErrorFromTheDriver_isUnknown() {
    server.respondToQuery(
        DESC,
        FakeSnowflakeServer.queryError(
            "001003", "42000", "SQL compilation error:\nsyntax error line 1 at position 0 unexpected 'DESC'."));

    assertEquals(DynamicTableState.UNKNOWN, check());
  }

  @Test
  void insufficientPrivilegesFromTheDriver_isUnknown() {
    server.respondToQuery(
        DESC,
        FakeSnowflakeServer.queryError(
            "003001", "42501", "SQL access control error:\nInsufficient privileges to operate on dynamic table."));

    assertEquals(DynamicTableState.UNKNOWN, check());
  }

  @Test
  void missingTable_runsTheCreateScriptOnceAndStopsChecking() throws Exception {
    StreamkapQueryTemplate template = template(true);
    server.respondToQuery(
        "DESC DYNAMIC TABLE",
        FakeSnowflakeServer.queryError(
            "002003", "02000", "SQL compilation error:\nDynamic table 'ORDERS_DT' does not exist or not authorized."));

    runSchemaCheck(template);
    runSchemaCheck(template);

    assertEquals(1, createScripts().size(), "queries: " + server.queriesSent());
    assertEquals(1, describes().size(), "a created table is not checked again: " + server.queriesSent());
  }

  @Test
  void unknownExistence_neverRunsTheCreateScript() throws Exception {
    StreamkapQueryTemplate template = template(true);
    server.respondToQuery(
        "DESC DYNAMIC TABLE",
        FakeSnowflakeServer.queryError("003001", "42501", "SQL access control error:\nInsufficient privileges."));

    runSchemaCheck(template);
    runSchemaCheck(template);

    assertEquals(Collections.emptyList(), createScripts());
    assertEquals(2, describes().size(), "UNKNOWN is re-checked on the next interval: " + server.queriesSent());
  }

  private void runSchemaCheck(StreamkapQueryTemplate template) throws InterruptedException {
    Schema schema = SchemaBuilder.struct().field("id", Schema.INT32_SCHEMA).build();
    SinkRecord record =
        new SinkRecord(TOPIC, 0, schema, new Struct(schema).put("id", 1), schema,
            new Struct(schema).put("id", 1), 0);
    Thread.sleep(5);
    template.checkSchemaChanges(Collections.singletonList(record), new HashMap<>(), service);
  }

  private List<String> createScripts() {
    return server.queriesSent().stream()
        .filter(sql -> sql.startsWith("CREATE OR REPLACE DYNAMIC TABLE"))
        .collect(Collectors.toList());
  }

  private List<String> describes() {
    return server.queriesSent().stream()
        .filter(sql -> sql.startsWith("DESC DYNAMIC TABLE"))
        .collect(Collectors.toList());
  }

  private int driverErrorCode(String sql) throws Exception {
    try (Statement stmt = service.getConnection().createStatement()) {
      stmt.executeQuery(sql);
    } catch (SQLException e) {
      return e.getErrorCode();
    }
    return 0;
  }
}
