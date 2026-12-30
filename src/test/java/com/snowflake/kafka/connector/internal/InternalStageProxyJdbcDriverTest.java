package com.snowflake.kafka.connector.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.snowflake.kafka.connector.SnowflakeSinkConnectorConfig;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;
import net.snowflake.client.internal.jdbc.cloud.storage.CloudStorageProxyFactory;
import net.snowflake.client.jdbc.internal.azure.core.http.ProxyOptions;
import net.snowflake.client.jdbc.internal.software.amazon.awssdk.http.nio.netty.ProxyConfiguration;
import org.junit.jupiter.api.Test;

/** STR-5206: SnowflakeInternalStage hands its proxy properties (nonProxyHosts defaulted to "") to the JDBC 4.x sessionless upload; the driver's proxy factories must accept them for every cloud and still proxy the stage host. Azure's check mirrors its Netty client: a host bypasses the proxy only when the nonProxyHosts pattern matches it in full. */
public class InternalStageProxyJdbcDriverTest {

  private static Properties stageProxyProperties(String nonProxyHosts) {
    Map<String, String> config = new HashMap<>();
    config.put(SnowflakeSinkConnectorConfig.JVM_PROXY_HOST, "proxy.internal");
    config.put(SnowflakeSinkConnectorConfig.JVM_PROXY_PORT, "3128");
    if (nonProxyHosts != null) {
      config.put(SnowflakeSinkConnectorConfig.JVM_NON_PROXY_HOSTS, nonProxyHosts);
    }
    // what SnowflakeInternalStage's constructor stores
    return InternalUtils.withEmptyNonProxyHostsIfMissing(
        InternalUtils.generateProxyParametersIfRequired(config));
  }

  private static boolean azureBypassesProxy(ProxyOptions options, String host) {
    String nonProxyHosts = options.getNonProxyHosts();
    return nonProxyHosts != null
        && Pattern.compile(nonProxyHosts, Pattern.CASE_INSENSITIVE).matcher(host).matches();
  }

  @Test
  void azure_withoutNonProxyHosts_proxiesTheStageHost() throws Exception {
    ProxyOptions options =
        CloudStorageProxyFactory.createSessionlessProxyOptionsForAzure(stageProxyProperties(null));

    assertEquals("proxy.internal", options.getAddress().getHostString());
    assertEquals(3128, options.getAddress().getPort());
    assertFalse(azureBypassesProxy(options, "sfcaccount.blob.core.windows.net"));
  }

  @Test
  void azure_withNonProxyHosts_keepsTheUsersBypassList() throws Exception {
    ProxyOptions options =
        CloudStorageProxyFactory.createSessionlessProxyOptionsForAzure(
            stageProxyProperties("*.internal"));

    assertTrue(azureBypassesProxy(options, "storage.internal"));
    assertFalse(azureBypassesProxy(options, "sfcaccount.blob.core.windows.net"));
  }

  @Test
  void s3_withoutNonProxyHosts_proxiesEverything() throws Exception {
    ProxyConfiguration configuration =
        CloudStorageProxyFactory.createSessionlessProxyConfigurationForS3(stageProxyProperties(null));

    assertEquals("proxy.internal", configuration.host());
    assertEquals(3128, configuration.port());
    assertTrue(configuration.nonProxyHosts().isEmpty(), "nonProxyHosts: " + configuration.nonProxyHosts());
  }

  @Test
  void gcs_withoutNonProxyHosts_buildsAProxiedTransport() throws Exception {
    assertNotNull(
        CloudStorageProxyFactory.createSessionlessHttpTransportForGCS(stageProxyProperties(null)));
  }
}
