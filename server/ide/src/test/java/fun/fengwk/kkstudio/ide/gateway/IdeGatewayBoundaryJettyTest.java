package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.servlet.FilterHolder;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;

/** Runs origin and packaged-static routing through a real Jetty EE11 servlet filter chain. */
class IdeGatewayBoundaryJettyTest {

  private static final String ENV = "9007199254740993";
  private static final String VIEW = "22222222-2222-4222-8222-222222222222";
  private static final String VERSION = "4.149.0-test";
  private static final String ASSET = "workbench asset fixture";

  private Server server;
  private ServerConnector studioConnector;
  private ServerConnector ideConnector;
  private int idePort;
  private ClassLoader previousContextLoader;
  private URLClassLoader fixtureClassLoader;

  @BeforeEach
  void startJetty(@TempDir Path resources) throws Exception {
    Files.writeString(
        resources.resolve("kk-studio-managed-runtime.json"),
        "{\"codeServerVersion\":\"" + VERSION + "\"}");
    Path asset =
        resources.resolve("ide-static").resolve(VERSION).resolve("lib/vscode/out/workbench.js");
    Files.createDirectories(asset.getParent());
    Files.writeString(asset, ASSET);
    previousContextLoader = Thread.currentThread().getContextClassLoader();
    fixtureClassLoader =
        new URLClassLoader(new URL[] {resources.toUri().toURL()}, previousContextLoader);
    Thread.currentThread().setContextClassLoader(fixtureClassLoader);

    server = new Server();
    ideConnector = new ServerConnector(server);
    ideConnector.setHost("127.0.0.1");
    ideConnector.setPort(0);
    ideConnector.open();
    idePort = ideConnector.getLocalPort();
    server.addConnector(ideConnector);
    studioConnector = new ServerConnector(server);
    studioConnector.setHost("127.0.0.1");
    studioConnector.setPort(0);
    server.addConnector(studioConnector);

    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayOrigins origins = new IdeGatewayOrigins("http://127.0.0.1:" + idePort);
    assertEquals("/ide-static/" + VERSION, origins.staticBase());
    Filter filter = new IdeGatewayFilter(dataPlane, origins);
    ServletContextHandler context = new ServletContextHandler("/");
    context.addFilter(
        new FilterHolder(filter), "/*", EnumSet.of(DispatcherType.REQUEST, DispatcherType.ERROR));
    context.addServlet(
        new ServletHolder(
            new HttpServlet() {
              @Override
              protected void doGet(HttpServletRequest request, HttpServletResponse response)
                  throws IOException {
                response.setStatus(HttpServletResponse.SC_OK);
                response.getWriter().write("studio-app");
              }
            }),
        "/*");
    server.setHandler(context);
    server.start();
  }

  @AfterEach
  void stopJetty() throws Exception {
    try {
      if (server != null) {
        server.stop();
      }
    } finally {
      if (ideConnector != null) {
        ideConnector.close();
      }
      Thread.currentThread().setContextClassLoader(previousContextLoader);
      if (fixtureClassLoader != null) {
        fixtureClassLoader.close();
      }
    }
  }

  @Test
  void deniesStudioIdePathsAndAllowsUnrelatedStudioRoutes() throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    HttpResponse<String> denied =
        send(client, studioConnector.getLocalPort(), "/ide/" + ENV + "/" + VIEW + "/index.html");
    HttpResponse<String> unrelated = send(client, studioConnector.getLocalPort(), "/workspace");

    assertEquals(404, denied.statusCode());
    assertEquals(200, unrelated.statusCode());
    assertEquals("studio-app", unrelated.body());
  }

  @Test
  void ideOriginServesOnlyViewRoutesAndPackagedStaticFiles() throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    HttpResponse<String> route = send(client, idePort, "/ide/" + ENV + "/" + VIEW + "/source");
    HttpResponse<String> unrelated = send(client, idePort, "/workspace");
    HttpResponse<String> error = send(client, idePort, "/error");
    HttpResponse<String> staticAsset =
        send(client, idePort, "/ide-static/" + VERSION + "/lib/vscode/out/workbench.js");
    HttpResponse<String> head =
        send(client, idePort, "/ide-static/" + VERSION + "/lib/vscode/out/workbench.js", "HEAD");
    HttpResponse<String> post =
        send(client, idePort, "/ide-static/" + VERSION + "/lib/vscode/out/workbench.js", "POST");
    HttpResponse<String> wrongVersion =
        send(client, idePort, "/ide-static/4.0.0/lib/vscode/out/workbench.js");

    assertEquals(200, route.statusCode());
    assertEquals(404, unrelated.statusCode());
    assertEquals(404, error.statusCode());
    assertEquals(200, staticAsset.statusCode());
    assertEquals(ASSET, staticAsset.body());
    assertEquals(
        "public, max-age=31536000, immutable",
        staticAsset.headers().firstValue("Cache-Control").orElseThrow());
    assertEquals(200, head.statusCode());
    assertTrue(head.body().isEmpty());
    assertEquals(405, post.statusCode());
    assertEquals("GET, HEAD", post.headers().firstValue("Allow").orElseThrow());
    assertEquals(404, wrongVersion.statusCode());
  }

  private HttpResponse<String> send(HttpClient client, int port, String path) throws Exception {
    return send(client, port, path, "GET");
  }

  private HttpResponse<String> send(HttpClient client, int port, String path, String method)
      throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    if ("HEAD".equals(method)) {
      request.HEAD();
    } else if ("POST".equals(method)) {
      request.POST(HttpRequest.BodyPublishers.noBody());
    } else {
      request.GET();
    }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
