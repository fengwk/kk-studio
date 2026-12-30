package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.jetty.JettyServerCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;
import fun.fengwk.kkstudio.platform.cluster.JdbcClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.web.WebTestApplication;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Two loopback Jetty servers with distinct HTTPS cluster endpoints and the same test database. */
@Import(IdeWorkbenchCluster.InternalConnector.class)
abstract class IdeWorkbenchCluster extends IdeProductionChainSupport {
  private static final String PASSWORD = UUID.randomUUID().toString();
  @TempDir static Path tlsDirectory;

  @Autowired
  @Qualifier("nodeInstanceId")
  UUID ownerNodeId;

  @Autowired private ClusterProperties cluster;
  @Autowired private JdbcClusterNodeRegistry nodes;
  @Autowired private EnvironmentOwnerRoutes owners;
  ServletWebServerApplicationContext peer;

  @BeforeAll
  static void createLoopbackCertificate() throws Exception {
    var builder =
        new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair",
            "-alias",
            "loopback",
            "-keyalg",
            "RSA",
            "-dname",
            "CN=localhost",
            "-ext",
            "SAN=dns:localhost",
            "-validity",
            "2",
            "-storetype",
            "PKCS12",
            "-keystore",
            store().toString(),
            "-storepass:env",
            "TEST_STORE_PASSWORD");
    builder.environment().put("TEST_STORE_PASSWORD", PASSWORD);
    Process process = builder.start();
    try {
      if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
        throw new IllegalStateException("failed to create the Jetty test certificate");
      }
    } finally {
      process.destroyForcibly();
    }
  }

  private static Path store() {
    return tlsDirectory.resolve("loopback.p12");
  }

  private static Map<String, Object> internalProperties() throws IOException {
    try (var socket = new ServerSocket(0)) {
      return Map.of(
          "kk-studio.cluster.internal-url",
          "https://localhost:" + socket.getLocalPort(),
          "kk-studio.cluster.ssl-bundle",
          "workbench",
          "spring.ssl.bundle.jks.workbench.truststore.location",
          store().toUri().toString(),
          "spring.ssl.bundle.jks.workbench.truststore.password",
          PASSWORD,
          "spring.ssl.bundle.jks.workbench.truststore.type",
          "PKCS12");
    }
  }

  @DynamicPropertySource
  static void ownerProperties(DynamicPropertyRegistry registry) throws IOException {
    internalProperties().forEach((key, value) -> registry.add(key, () -> value));
  }

  @BeforeEach
  void startPeer() throws IOException {
    // The shared schema was reset after A started, so publish A before starting B.
    nodes.registerLocalNode(cluster.internalOrigin().orElseThrow(), cluster.getNodeLease());
    var properties = new HashMap<>(internalProperties());
    properties.put("kk-studio.cluster.secret", cluster.getSecret());
    properties.put("kk-studio.ide.origin", ideOrigin());
    properties.put("spring.datasource.url", sharedJdbcUrl());
    properties.put("spring.datasource.username", sharedJdbcUsername());
    properties.put("spring.datasource.password", sharedJdbcPassword());
    var app = new SpringApplication(WebTestApplication.class, InternalConnector.class);
    // Override the application profile without putting test credentials on the command line.
    app.addInitializers(
        context ->
            context
                .getEnvironment()
                .getPropertySources()
                .addFirst(new MapPropertySource("workbench-peer", properties)));
    peer =
        (ServletWebServerApplicationContext)
            app.run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.flyway.enabled=false",
                "--kk-studio.harness.runtime.workers-enabled=false");
    assertNotEquals(ownerNodeId, peerNodeId());
    assertEquals(
        peer.getBean(ClusterProperties.class).internalOrigin().orElseThrow(),
        nodes.liveInternalOrigin(peerNodeId()).orElseThrow());
  }

  @AfterEach
  void stopPeer() {
    if (peer != null) {
      peer.close();
    }
  }

  UUID peerNodeId() {
    return peer.getBean("nodeInstanceId", UUID.class);
  }

  void assertOwnedByFirstNode(String environmentId) {
    var id = EnvironmentId.parse(environmentId);
    assertEquals(ClusterOwnerRoute.local(ownerNodeId), owners.route(id).orElseThrow());
    assertEquals(
        ClusterOwnerRoute.remote(ownerNodeId),
        peer.getBean(EnvironmentOwnerRoutes.class).route(id).orElseThrow());
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class InternalConnector {
    @Bean
    JettyServerCustomizer clusterTls(ClusterProperties properties) {
      return server -> {
        var ssl = new SslContextFactory.Server();
        ssl.setKeyStorePath(store().toString());
        ssl.setKeyStorePassword(PASSWORD);
        var https = new HttpConfiguration();
        https.addCustomizer(new SecureRequestCustomizer());
        var connector =
            new ServerConnector(
                server,
                new SslConnectionFactory(ssl, "http/1.1"),
                new HttpConnectionFactory(https));
        connector.setHost("127.0.0.1");
        connector.setPort(properties.internalOrigin().orElseThrow().getPort());
        server.addConnector(connector);
      };
    }
  }
}
