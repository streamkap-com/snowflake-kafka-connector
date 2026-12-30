package com.snowflake.kafka.connector.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.snowflake.kafka.connector.SnowflakeSinkConnectorConfig;
import com.snowflake.kafka.connector.Utils;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.security.KeyPairGenerator;
import java.sql.Connection;
import java.sql.Driver;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * STR-5027 on JDBC 4.4.1: a key-pair login answered with HTTP 503 must give up once loginTimeout passes and must not keep a pooled HTTP connection leased. JDBC 3.26.1 retried such a login forever and leaked one connection per retry until the JVM-wide pool (300) was empty and every heartbeat and login blocked; 3.28.0 honors loginTimeout but still leaks one connection per failed login.
 *
 * <p>Each scenario runs in a fresh class loader (its own driver statics) with the driver's pool cut to POOL_SIZE through net.snowflake.jdbc.max_connections(_per_route), fails POOL_SIZE + 1 logins against the fake Snowflake, then logs in once more after it recovers: a leaked lease starves that last login, an endless retry never ends a failed one. The 3.x scenarios prove the detector catches both on the known-bad drivers; they skip when those jars are not in the local Maven repository.
 */
public class SnowflakeLoginRetryConnectionLeakTest {

  private static final int POOL_SIZE = 2;
  private static final int FAILED_LOGINS = POOL_SIZE + 1;
  private static final int LOGIN_TIMEOUT_SECONDS = 2;
  private static final long LOGIN_BOUND_SECONDS = 20;
  private static final String[] POOL_PROPERTIES = {
    "net.snowflake.jdbc.max_connections", "net.snowflake.jdbc.max_connections_per_route"
  };
  private static final String JDBC3_DRIVER = "net.snowflake.client.jdbc.SnowflakeDriver";
  private static final String JDBC4_DRIVER = "net.snowflake.client.api.driver.SnowflakeDriver";
  private static final Map<String, String> savedPoolProperties = new HashMap<>();
  private static String privateKey;

  private FakeSnowflakeServer server;
  // daemon threads: a login that never returns must not keep the test JVM alive
  private final ExecutorService executor =
      Executors.newCachedThreadPool(
          task -> {
            Thread thread = new Thread(task, "str5027-login");
            thread.setDaemon(true);
            return thread;
          });

  /** Read once per class loader, when its driver builds its first HTTP client. */
  private static void setDriverPool(int connections) {
    for (String property : POOL_PROPERTIES) {
      System.setProperty(property, String.valueOf(connections));
    }
  }

  @BeforeAll
  static void shrinkTheDriverPool() throws Exception {
    System.setProperty("net.snowflake.jdbc.disablePlatformDetection", "true");
    for (String property : POOL_PROPERTIES) {
      savedPoolProperties.put(property, System.getProperty(property));
    }
    setDriverPool(POOL_SIZE);
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    privateKey =
        Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
  }

  @AfterAll
  static void restoreTheDriverPool() {
    savedPoolProperties.forEach(
        (property, value) -> {
          if (value == null) {
            System.clearProperty(property);
          } else {
            System.setProperty(property, value);
          }
        });
  }

  @BeforeEach
  void startServer() throws Exception {
    server = FakeSnowflakeServer.start();
  }

  @AfterEach
  void stopServer() {
    executor.shutdownNow();
    server.close();
  }

  private Map<String, String> config() {
    Map<String, String> config = new HashMap<>();
    config.put(Utils.NAME, "str5027_login_retry");
    config.put(Utils.SF_URL, server.connectorUrl());
    config.put(Utils.SF_USER, "kafka_user");
    config.put(Utils.SF_PRIVATE_KEY, privateKey);
    config.put(Utils.SF_DATABASE, "DB");
    config.put(Utils.SF_SCHEMA, "SCHEMA");
    config.put(SnowflakeSinkConnectorConfig.SNOWFLAKE_JDBC_MAP, "loginTimeout:" + LOGIN_TIMEOUT_SECONDS);
    return config;
  }

  @Test
  void jdbc441_productionFactory_failedLoginsEndInTimeAndLeaveThePoolUsable() throws Exception {
    try (URLClassLoader loader = JdbcDriverClassLoaders.connectorClasspath()) {
      Outcome outcome = run(loader, () -> openThroughFactory(loader, config()));

      assertHealthy(outcome);
    }
  }

  @Test
  void jdbc441_driver_failedLoginsEndInTimeAndLeaveThePoolUsable() throws Exception {
    try (URLClassLoader loader = JdbcDriverClassLoaders.onlyJdbc("4.4.1")) {
      assertHealthy(run(loader, driverLogin(loader, JDBC4_DRIVER)));
    }
  }

  @Test
  void detectorCatches_jdbc3_28_0_leakingOneConnectionPerFailedLogin() throws Exception {
    try (URLClassLoader loader = JdbcDriverClassLoaders.onlyJdbc("3.28.0")) {
      Outcome outcome = run(loader, driverLogin(loader, JDBC3_DRIVER));

      // the first POOL_SIZE failed logins each strand one lease, then nothing gets a connection
      assertEquals(POOL_SIZE, outcome.failedLoginMillis.size(), outcome::toString);
      assertTrue(outcome.starved(), outcome::toString);
    }
  }

  @Test
  void detectorCatches_jdbc3_26_1_retryingTheFirstLoginPastItsTimeout() throws Exception {
    // the default 300-connection pool, so the hang is the endless retry, not a starved pool
    setDriverPool(300);
    try (URLClassLoader loader = JdbcDriverClassLoaders.onlyJdbc("3.26.1")) {
      Outcome outcome = run(loader, driverLogin(loader, JDBC3_DRIVER));

      assertEquals(Integer.valueOf(1), outcome.hungLogin, outcome::toString);
      // JDBC 4.4.1 sends 3 login requests per 2s loginTimeout
      assertTrue(outcome.loginRequests > 5, outcome::toString);
    } finally {
      setDriverPool(POOL_SIZE);
    }
  }

  private static void assertHealthy(Outcome outcome) {
    assertNull(
        outcome.hungLogin,
        () -> "a login answered with HTTP 503 did not end within " + LOGIN_BOUND_SECONDS + "s: " + outcome);
    assertEquals(FAILED_LOGINS, outcome.failedLoginMillis.size(), outcome::toString);
    assertTrue(
        outcome.loginRequests > FAILED_LOGINS,
        () -> "the driver never retried a 503, so the retry path was not exercised: " + outcome);
    assertTrue(
        outcome.recovered,
        () -> "after " + FAILED_LOGINS + " failed logins a good login could not get a pooled connection: " + outcome);
  }

  /** What happened to FAILED_LOGINS logins against HTTP 503 and one login after the fake Snowflake recovered. */
  private static final class Outcome {
    final List<Long> failedLoginMillis = new ArrayList<>();
    Integer hungLogin; // 1-based login that did not end within LOGIN_BOUND_SECONDS
    int loginRequests;
    boolean recovered;
    String recoveryError;

    boolean starved() {
      return hungLogin != null || !recovered;
    }

    @Override
    public String toString() {
      return "failedLoginMillis="
          + failedLoginMillis
          + ", hungLogin="
          + hungLogin
          + ", loginRequests="
          + loginRequests
          + ", recovered="
          + recovered
          + (recoveryError == null ? "" : ", recoveryError=" + recoveryError);
    }
  }

  private Outcome run(ClassLoader loader, Callable<AutoCloseable> login) throws Exception {
    Outcome outcome = new Outcome();
    server.failLoginsWith(503);
    for (int i = 1; i <= FAILED_LOGINS; i++) {
      long start = System.nanoTime();
      Future<AutoCloseable> attempt = executor.submit(inLoader(loader, login));
      try {
        attempt.get(LOGIN_BOUND_SECONDS, TimeUnit.SECONDS).close();
        throw new AssertionError("login " + i + " succeeded against HTTP 503");
      } catch (TimeoutException e) {
        attempt.cancel(true);
        outcome.hungLogin = i;
        outcome.loginRequests = server.requestsTo(FakeSnowflakeServer.LOGIN_PATH).size();
        return outcome;
      } catch (ExecutionException e) {
        outcome.failedLoginMillis.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
      }
    }
    outcome.loginRequests = server.requestsTo(FakeSnowflakeServer.LOGIN_PATH).size();

    server.acceptLogins();
    Future<AutoCloseable> recovery = executor.submit(inLoader(loader, login));
    try {
      recovery.get(LOGIN_BOUND_SECONDS, TimeUnit.SECONDS).close();
      outcome.recovered = true;
    } catch (TimeoutException e) {
      recovery.cancel(true);
      outcome.recoveryError = "no connection within " + LOGIN_BOUND_SECONDS + "s";
    } catch (ExecutionException e) {
      outcome.recoveryError = String.valueOf(rootCause(e));
    }
    return outcome;
  }

  /** Runs the login with the scenario's loader as context class loader, as Kafka Connect does for a plugin. */
  private static Callable<AutoCloseable> inLoader(ClassLoader loader, Callable<AutoCloseable> login) {
    return () -> {
      Thread.currentThread().setContextClassLoader(loader);
      return login.call();
    };
  }

  /** SnowflakeConnectionServiceFactory in the given loader: the connector's production login path. */
  private static AutoCloseable openThroughFactory(ClassLoader loader, Map<String, String> config)
      throws Exception {
    try {
      Class<?> factory =
          Class.forName(SnowflakeConnectionServiceFactory.class.getName(), true, loader);
      Object builder = factory.getMethod("builder").invoke(null);
      builder.getClass().getMethod("setProperties", Map.class).invoke(builder, config);
      Object service = builder.getClass().getMethod("build").invoke(builder);
      Method close =
          Class.forName(SnowflakeConnectionService.class.getName(), true, loader).getMethod("close");
      return () -> close.invoke(service);
    } catch (InvocationTargetException e) {
      throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
    }
  }

  /** The given loader's driver logging in with the JDBC properties the connector builds for config(). */
  private Callable<AutoCloseable> driverLogin(ClassLoader loader, String driverClass) {
    Map<String, String> config = config();
    Properties properties =
        SnowflakeConnectionServiceFactory.builder().setProperties(config).getProperties();
    String url = new SnowflakeURL(config.get(Utils.SF_URL)).getJdbcUrl();
    return () -> {
      Driver driver =
          (Driver) Class.forName(driverClass, true, loader).getDeclaredConstructor().newInstance();
      Properties copy = new Properties();
      copy.putAll(properties);
      Connection connection = driver.connect(url, copy);
      if (connection == null) {
        throw new IllegalStateException(driverClass + " rejected " + url);
      }
      return connection;
    };
  }

  private static Throwable rootCause(Throwable t) {
    while (t.getCause() != null && t.getCause() != t) {
      t = t.getCause();
    }
    return t;
  }
}
