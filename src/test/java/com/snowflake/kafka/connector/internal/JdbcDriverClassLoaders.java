package com.snowflake.kafka.connector.internal;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** Fresh class loaders with their own copy of the driver's static state (HTTP client pools): either the connector's whole test classpath, or one snowflake-jdbc version alone. Other versions come from the local Maven repository next to the pinned jar; a missing one skips the calling test (mvn dependency:get -Dartifact=net.snowflake:snowflake-jdbc:3.26.1). */
final class JdbcDriverClassLoaders {

  private static final Pattern SNOWFLAKE_JDBC_JAR =
      Pattern.compile("snowflake-jdbc-[0-9][^/\\\\]*\\.jar");

  private JdbcDriverClassLoaders() {}

  /** The connector's test classpath (connector, pinned JDBC, dependencies) in a new loader. */
  static URLClassLoader connectorClasspath() throws MalformedURLException {
    List<URL> urls = new ArrayList<>();
    for (String entry : testClasspath()) {
      if (!entry.isEmpty()) {
        urls.add(new File(entry).toURI().toURL());
      }
    }
    return new URLClassLoader(
        "connector-classpath", urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
  }

  /** Only this snowflake-jdbc jar, which bundles all its dependencies. */
  static URLClassLoader onlyJdbc(String version) throws MalformedURLException {
    Path jar = jdbcJar(version);
    assumeTrue(Files.isRegularFile(jar), "snowflake-jdbc " + version + " is not in the local Maven repository: " + jar);
    return new URLClassLoader(
        "snowflake-jdbc-" + version, new URL[] {jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
  }

  private static Path jdbcJar(String version) {
    // <repo>/net/snowflake/snowflake-jdbc/<pinned>/snowflake-jdbc-<pinned>.jar is on the test classpath
    Path pinned =
        testClasspath().stream()
            .filter(entry -> SNOWFLAKE_JDBC_JAR.matcher(new File(entry).getName()).matches())
            .map(Paths::get)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("no snowflake-jdbc jar on the test classpath"));
    return pinned.getParent().getParent().resolve(version).resolve("snowflake-jdbc-" + version + ".jar");
  }

  private static List<String> testClasspath() {
    String surefire = System.getProperty("surefire.test.class.path");
    String classpath =
        surefire != null && !surefire.isEmpty() ? surefire : System.getProperty("java.class.path");
    return Arrays.asList(classpath.split(File.pathSeparator));
  }
}
