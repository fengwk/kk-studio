package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.websocket.server.config.JettyWebSocketServletContainerInitializer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.ssl.SslStoreBundle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.platform.cluster.ClusterConfiguration;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;

import javax.net.ssl.SSLHandshakeException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

public class RelayNodeClientTlsTest {
  private static final String STORE_PASSWORD = "test-store";

  @TempDir Path tls;

  @Test
  @Timeout(60)
  void opensRemoteHopWithOnlyClusterBundleTrust() throws Exception {
    Path serverStore = tls.resolve("owner.p12");
    KeyStore trust = generateOwnerCertificate(serverStore);
    var ssl = new SslContextFactory.Server();
    ssl.setKeyStorePath(serverStore.toString());
    ssl.setKeyStorePassword(STORE_PASSWORD);
    Server server = new Server();
    var connector = new ServerConnector(server, ssl);
    connector.setHost("127.0.0.1");
    server.addConnector(connector);
    var servlet = new ServletContextHandler("/");
    JettyWebSocketServletContainerInitializer.configure(
        servlet,
        (context, container) ->
            container.addMapping("/internal/relay/*", (request, response) -> new OwnerSocket()));
    server.setHandler(servlet);
    try (var context = new AnnotationConfigApplicationContext();
        var defaultTrust = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
      server.start();
      int port = connector.getLocalPort();
      var local = new WebSocket.Listener() {};
      var rejected =
          assertThrows(
              ExecutionException.class,
              () ->
                  defaultTrust
                      .newWebSocketBuilder()
                      .buildAsync(
                          URI.create("wss://127.0.0.1:" + port + "/internal/relay/test"), local)
                      .get(5, TimeUnit.SECONDS)
                      .abort());
      assertInstanceOf(SSLHandshakeException.class, rejected.getCause());

      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource("test", Map.of("kk-studio.cluster.ssl-bundle", "private-ca")));
      var bundle = SslBundle.of(SslStoreBundle.of(null, null, trust));
      context.registerBean(
          SslBundles.class, () -> new DefaultSslBundleRegistry("private-ca", bundle));
      context.registerBean(JdbcClient.class, () -> mock(JdbcClient.class));
      context.registerBean(
          PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
      context.registerBean("nodeInstanceId", UUID.class, UUID::randomUUID);
      context.registerBean(
          ClusterInternalAuthentication.class, () -> mock(ClusterInternalAuthentication.class));
      context.registerBean(
          RealtimeSubscriptionService.class, () -> mock(RealtimeSubscriptionService.class));
      context.register(ClusterConfiguration.class, RelayNodeClient.class);
      context.refresh();
      var route =
          new ClusterOwnerRoute(UUID.randomUUID(), URI.create("https://127.0.0.1:" + port), false);
      var target =
          new RelayTickets.Daemon(
              UUID.randomUUID(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              RelayTickets.encode(new byte[32]));
      // The old relay client ignored the selected bundle and failed TLS before the upgrade.
      try (var hop = context.getBean(RelayNodeClient.class).open(route, target, new byte[] {1})) {
        assertEquals(42, hop.input().read());
      }
    } finally {
      server.stop();
    }
  }

  public static final class OwnerSocket implements Session.Listener {
    @Override
    public void onWebSocketOpen(Session session) {
      session.sendBinary(ByteBuffer.wrap(new byte[] {42}), Callback.NOOP);
      session.demand();
    }
  }

  private KeyStore generateOwnerCertificate(Path owner) throws Exception {
    Path ca = tls.resolve("ca.p12");
    Path root = tls.resolve("root.cer");
    Path request = tls.resolve("owner.csr");
    Path leaf = tls.resolve("owner.cer");
    keytool(
        ca,
        "-genkeypair",
        "-alias",
        "root",
        "-keyalg",
        "EC",
        "-dname",
        "CN=Private Relay Test CA",
        "-ext",
        "bc:c");
    keytool(ca, "-exportcert", "-alias", "root", "-file", root.toString());
    keytool(owner, "-genkeypair", "-alias", "owner", "-keyalg", "EC", "-dname", "CN=127.0.0.1");
    keytool(owner, "-certreq", "-alias", "owner", "-file", request.toString());
    keytool(
        ca,
        "-gencert",
        "-alias",
        "root",
        "-infile",
        request.toString(),
        "-outfile",
        leaf.toString(),
        "-ext",
        "san=ip:127.0.0.1");
    keytool(owner, "-importcert", "-alias", "root", "-file", root.toString(), "-noprompt");
    keytool(owner, "-importcert", "-alias", "owner", "-file", leaf.toString(), "-noprompt");
    var trust = KeyStore.getInstance("PKCS12");
    trust.load(null, null);
    try (var certificate = Files.newInputStream(root)) {
      trust.setCertificateEntry(
          "root", CertificateFactory.getInstance("X.509").generateCertificate(certificate));
    }
    return trust;
  }

  private static void keytool(Path store, String... arguments) throws Exception {
    var command =
        new ArrayList<>(
            List.of(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-keystore",
                store.toString(),
                "-storepass",
                STORE_PASSWORD));
    command.addAll(List.of(arguments));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    try {
      assertTrue(process.waitFor(10, TimeUnit.SECONDS), "keytool timed out");
      assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
    } finally {
      process.destroyForcibly();
    }
  }
}
