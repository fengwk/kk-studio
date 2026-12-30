package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.ServletContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ApplicationContext;

import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 验证真实运行的 Boot 4 平台：内嵌容器必须提供 Servlet 6.1 能力，且 classpath 上所有 Netty 构件必须共享同一个 4.2.x 安全修订版本。
 *
 * <p>从活容器与已解析构件自带的版本清单读取平台 major/minor，验证安全补丁升级后平台契约与构件版本一致性。
 */
class BootPlatformCompatibilityIntegrationTest extends WebPostgresTestSupport {

  /** Jetty 的 {@code server.info} 形如 {@code jetty/12.1.12}；只取 major，不写死 patch。 */
  private static final Pattern JETTY_MAJOR_VERSION =
      Pattern.compile("jetty/(\\d+)", Pattern.CASE_INSENSITIVE);

  /** 每个 Netty 构件都自带该清单，逐条记录自身 artifactId 与版本，用于核对构件间是否一致。 */
  private static final String NETTY_VERSION_MANIFEST = "META-INF/io.netty.versions.properties";

  private static final String NETTY_VERSION_SUFFIX = ".version";

  @LocalServerPort private int port;

  @Autowired private ApplicationContext applicationContext;

  /**
   * 测试意图：Boot 4.0.x 支持 Servlet 6.1 容器（Jetty 12.x）。真实 HTTP 往返证明端口上确实有一个按 Servlet 6.1 提供服务的 Jetty
   * 12，且 classpath 上没有任何 Tomcat 构件。
   */
  @Test
  void embeddedContainerServesServlet61OnJetty12() throws Exception {
    assertTrue(port > 0, "the embedded container must listen on a real port");
    ServletContext servletContext =
        ((ServletWebServerApplicationContext) applicationContext).getServletContext();

    // 设置 schema 不依赖数据库、S3 或外部服务，200 证明容器在该端口提供 servlet 服务。
    HttpResponse<String> response =
        HttpClient.newHttpClient()
            .send(
                adminRequest(
                        URI.create("http://127.0.0.1:" + port + "/api/platform/settings/schema"))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString());
    assertEquals(
        200, response.statusCode(), "the embedded container must serve the settings schema");

    assertEquals(
        6, servletContext.getMajorVersion(), "Boot 4 requires a Servlet 6.1 or newer container");
    assertTrue(
        servletContext.getMinorVersion() >= 1,
        "Boot 4 requires a Servlet 6.1 or newer container, actual minor="
            + servletContext.getMinorVersion());

    String serverInfo = servletContext.getServerInfo();
    Matcher jettyMajor = JETTY_MAJOR_VERSION.matcher(serverInfo);
    assertTrue(jettyMajor.find(), "the embedded container must be Jetty, actual=" + serverInfo);
    assertEquals(
        12,
        Integer.parseInt(jettyMajor.group(1)),
        "Boot 4 supports Jetty 12.x, actual=" + serverInfo);

    assertThrows(
        ClassNotFoundException.class,
        () -> Class.forName("org.apache.catalina." + "startup.Tomcat"),
        "Tomcat classes must not be present on the classpath");
  }

  /**
   * 测试意图：AWS SDK 的 netty-nio-client、native epoll 等构件必须解析成同一个 4.2.x 版本。版本不一致会让 transport 与 native
   * transport 混用。
   */
  @Test
  void resolvedNettyArtifactsShareCentralPlatformVersion() throws Exception {
    var artifactVersions =
        readResolvedNettyArtifactVersions(
            getClass().getClassLoader().getResources(NETTY_VERSION_MANIFEST));
    assertFalse(
        artifactVersions.isEmpty(),
        "dependency management must resolve Netty for its direct users (AWS SDK netty-nio-client);"
            + " delete this assertion with the last Netty consumer");
    Set<String> distinctVersions = new TreeSet<>();
    artifactVersions.values().forEach(distinctVersions::addAll);
    assertEquals(
        1,
        distinctVersions.size(),
        "every resolved Netty artifact must share the centrally managed version, actual="
            + artifactVersions);
    String nettyVersion = distinctVersions.iterator().next();
    assertTrue(
        nettyVersion.startsWith("4.2."),
        "Boot 4.0.8 manages Netty 4.2.x, actual=" + nettyVersion + " for " + artifactVersions);
  }

  @Test
  void repeatedArtifactKeepsEveryVersion(@TempDir Path dir) throws Exception {
    URL first =
        Files.writeString(dir.resolve("first"), "netty-common.version=4.2.1.Final").toUri().toURL();
    URL second =
        Files.writeString(dir.resolve("second"), "netty-common.version=4.2.2.Final")
            .toUri()
            .toURL();
    for (var order :
        List.of(List.of(first, second), List.of(second, first), List.of(first, first))) {
      var versions = readResolvedNettyArtifactVersions(Collections.enumeration(order));
      assertEquals(
          order.getFirst().equals(order.getLast())
              ? Set.of("4.2.1.Final")
              : Set.of("4.2.1.Final", "4.2.2.Final"),
          versions.get("netty-common"));
    }
  }

  /** 汇总 classpath 上每个 Netty 构件自带清单里的 artifactId 与版本。 */
  private static Map<String, Set<String>> readResolvedNettyArtifactVersions(
      Enumeration<URL> manifests) throws Exception {
    Map<String, Set<String>> artifactVersions = new TreeMap<>();
    while (manifests.hasMoreElements()) {
      Properties manifest = new Properties();
      try (InputStream in = manifests.nextElement().openStream()) {
        manifest.load(in);
      }
      for (String key : manifest.stringPropertyNames()) {
        if (key.endsWith(NETTY_VERSION_SUFFIX)) {
          String artifact = key.substring(0, key.length() - NETTY_VERSION_SUFFIX.length());
          artifactVersions
              .computeIfAbsent(artifact, ignored -> new TreeSet<>())
              .add(manifest.getProperty(key));
        }
      }
    }
    return artifactVersions;
  }
}
