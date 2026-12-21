package com.snowflake.kafka.connector.templating;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.snowflake.kafka.connector.SnowflakeSinkConnectorConfig;
import com.snowflake.kafka.connector.Utils;
import com.snowflake.kafka.connector.internal.SnowflakeConnectionService;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.sink.SinkRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * STR-5160: a failed DESC DYNAMIC TABLE (HTTP 503, timeout) must not run the create script, which
 * starts with CREATE OR REPLACE and would drop a healthy dynamic table.
 */
public class StreamkapQueryTemplateExistenceCheckTest {

  private static final String TOPIC = "orders";
  private static final String CREATE_SQL =
      "CREATE OR REPLACE DYNAMIC TABLE {{table}}_DT TARGET_LAG='15 minutes' WAREHOUSE={{warehouse}}"
          + " AS SELECT * FROM {{table}}";
  private static final SQLException HTTP_503 =
      new SQLException("JDBC driver encountered communication error. Message: HTTP status=503.", "08001", 200002);
  private static final SQLException DOES_NOT_EXIST =
      new SQLException("SQL compilation error: Dynamic table 'ORDERS_DT' does not exist or not authorized.", "42S02",
          StreamkapQueryTemplate.SF_OBJECT_DOES_NOT_EXIST_ERROR_CODE);

  // DESC outcomes in order, the last one repeats; empty = DT exists
  private final Deque<Exception> descResults = new ArrayDeque<>();
  private final List<String> descCalls = new ArrayList<>();
  private final List<String> ddlCalls = new ArrayList<>();
  private SnowflakeConnectionService conn;
  private StreamkapQueryTemplate template;
  private SinkRecord record;

  @BeforeEach
  void setUp() {
    setUp("true");
  }

  private void setUp(String applyDynamicTableScript) {
    Statement stmt = (Statement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Statement.class},
        (proxy, method, args) -> {
          switch (method.getName()) {
            case "executeQuery":
              descCalls.add((String) args[0]);
              Exception result = descResults.size() > 1 ? descResults.poll() : descResults.peek();
              if (result != null) {
                throw result;
              }
              return null;
            case "executeUpdate":
              ddlCalls.add((String) args[0]);
              return 0;
            default:
              return null;
          }
        });
    Connection jdbc = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class},
        (proxy, method, args) -> "createStatement".equals(method.getName()) ? stmt : null);
    conn = (SnowflakeConnectionService) Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[] {SnowflakeConnectionService.class},
        (proxy, method, args) -> "getConnection".equals(method.getName()) ? jdbc : null);

    Map<String, String> config = new HashMap<>();
    config.put(SnowflakeSinkConnectorConfig.TOPICS, TOPIC);
    config.put(Utils.SF_WAREHOUSE, "WH");
    config.put(Utils.CREATE_SQL_EXECUTE_CONF, CREATE_SQL);
    config.put(Utils.SCHEMA_CHANGE_CHECK_MS, "1");
    config.put(Utils.APPLY_DYNAMIC_TABLE_SCRIPT_CONF, applyDynamicTableScript);
    template = StreamkapQueryTemplate.buildStreamkapQueryTemplateFromConfig(config);

    Schema schema = SchemaBuilder.struct().field("id", Schema.INT32_SCHEMA).build();
    record = new SinkRecord(TOPIC, 0, schema, new Struct(schema).put("id", 1), schema,
        new Struct(schema).put("id", 1), 0);
  }

  private void descReturns(Exception... results) {
    descResults.addAll(Arrays.asList(results));
  }

  private void runSchemaCheck() throws InterruptedException {
    Thread.sleep(5);
    template.checkSchemaChanges(Collections.singletonList(record), new HashMap<>(), conn);
  }

  private long createScriptRuns() {
    return ddlCalls.stream().filter(s -> s.trim().startsWith("CREATE OR REPLACE DYNAMIC TABLE ORDERS_DT")).count();
  }

  @Test
  void communicationError_isUnknown_andDoesNotReplaceTheTable() throws Exception {
    descReturns(HTTP_503);

    assertEquals(StreamkapQueryTemplate.DynamicTableState.UNKNOWN, template.checkIfDynamicTableExists("ORDERS_DT", conn));
    runSchemaCheck();
    runSchemaCheck();
    assertEquals(0, ddlCalls.size(), "a 503 on the existence check must not run the create script");
  }

  @Test
  void doesNotExistError_isMissing_andRunsTheCreateScriptOnce() throws Exception {
    descReturns(DOES_NOT_EXIST);

    assertEquals(StreamkapQueryTemplate.DynamicTableState.MISSING, template.checkIfDynamicTableExists("ORDERS_DT", conn));
    runSchemaCheck();
    runSchemaCheck();
    assertEquals(1, createScriptRuns());
  }

  @Test
  void objectDoesNotExistError2043_isMissing() throws Exception {
    descReturns(new SQLException("Object does not exist, or operation cannot be performed.", "02000",
        StreamkapQueryTemplate.SF_OBJECT_DOES_NOT_EXIST_OR_CANNOT_OPERATE_ERROR_CODE));

    assertEquals(StreamkapQueryTemplate.DynamicTableState.MISSING, template.checkIfDynamicTableExists("ORDERS_DT", conn));
  }

  @Test
  void unknownThenMissing_retriesOnTheNextInterval() throws Exception {
    descReturns(HTTP_503, DOES_NOT_EXIST);

    runSchemaCheck();
    assertEquals(0, ddlCalls.size());
    runSchemaCheck();
    assertEquals(1, createScriptRuns());
  }

  @Test
  void runtimeException_isUnknown() throws Exception {
    descReturns(new IllegalStateException("connection reset"));

    assertEquals(StreamkapQueryTemplate.DynamicTableState.UNKNOWN, template.checkIfDynamicTableExists("ORDERS_DT", conn));
    runSchemaCheck();
    assertEquals(0, ddlCalls.size());
  }

  @Test
  void dynamicTableScriptOff_runsNothing() throws Exception {
    setUp("false");
    descReturns(DOES_NOT_EXIST);

    runSchemaCheck();
    assertEquals(0, descCalls.size());
    assertEquals(0, ddlCalls.size());
  }

  @Test
  void existingTable_isCheckedOnce_notEveryInterval() throws Exception {
    runSchemaCheck();
    runSchemaCheck();
    runSchemaCheck();
    assertEquals(1, descCalls.size());
    assertEquals(0, ddlCalls.size());
  }
}
