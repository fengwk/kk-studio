package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestApplication;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** One browser origin alternates between two independently initialized Studio deployments. */
@EnabledIfSystemProperty(named = "kk-studio.it.ide.studio-ui", matches = "true")
@TestPropertySource(properties = "server.address=127.0.0.1")
class ChatSpaceDeploymentIsolationAcceptanceTest extends WebPostgresTestSupport {
  private static final long SPACE = 50L;
  private static final String TITLE = "Sidebar isolation";

  @Autowired private ServletWebServerApplicationContext first;
  @Autowired private ObjectMapper mapper;

  @Test
  void keepsSidebarWidthsSeparateForIdenticalAccountAndSpaceIds(@TempDir Path work)
      throws Exception {
    try (var second = startDeployment()) {
      var a = prepare(first);
      var b = prepare(second);
      assertNotEquals(a.get("deploymentId"), b.get("deploymentId"));
      assertEquals(a.get("id"), b.get("id"));
      runBrowser(work, a, b);
    }
  }

  private static ServletWebServerApplicationContext startDeployment() throws SQLException {
    String url;
    try (var connection = createIsolatedDatabase().getConnection()) {
      url = connection.getMetaData().getURL();
    }
    return (ServletWebServerApplicationContext)
        new SpringApplication(WebTestApplication.class)
            .run(
                "--spring.datasource.url=" + url,
                "--spring.datasource.username=" + sharedJdbcUsername(),
                "--spring.datasource.password=" + sharedJdbcPassword(),
                "--spring.flyway.enabled=false",
                "--kk-studio.harness.runtime.workers-enabled=false",
                "--server.port=0",
                "--server.address=127.0.0.1");
  }

  private static Map<String, String> prepare(ServletWebServerApplicationContext deployment) {
    var login =
        deployment
            .getBean(StudioAccountService.class)
            .login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    var user = login.user().id();
    // The fixture seeds the same account in each DB. Seed matching space IDs too, rather than
    // depending on two independent ID generators to collide.
    var jdbc = deployment.getBean(JdbcTemplate.class);
    jdbc.update(
        "insert into chat_space (id, title, default_for_user_id) values (?, ?, ?)",
        SPACE,
        TITLE,
        user);
    jdbc.update(
        "insert into chat_space_member (space_id, user_id, role) values (?, ?, 'OWNER')",
        SPACE,
        user);
    jdbc.update(
        """
        insert into chat_space_group (id, space_id, kind, name)
        values (51, ?, 'ROOT', 'ROOT'), (52, ?, 'TRASH', 'TRASH')
        """,
        SPACE,
        SPACE);
    return Map.of(
        "base", "http://127.0.0.1:" + deployment.getWebServer().getPort(),
        "deploymentId", deployment.getBean(StudioNoiseKeys.class).deploymentId().toString(),
        "id", user.toString(),
        "token", login.token());
  }

  private void runBrowser(Path work, Map<String, String> a, Map<String, String> b)
      throws Exception {
    Path studio = configured("studio-dist");
    Path node = configured("node");
    Path playwright = configured("playwright-module");
    assertTrue(Files.isRegularFile(studio.resolve("index.html")), "built Studio index is missing");
    assertTrue(Files.isExecutable(node), "Node executable is missing");
    assertTrue(Files.exists(playwright), "Playwright module is missing");

    String name = "chat-space-deployment-isolation.mjs";
    Path script = work.resolve(name);
    try (var in = getClass().getResourceAsStream(name)) {
      assertNotNull(in, "browser acceptance resource is missing");
      Files.copy(in, script);
    }
    Path log = work.resolve("browser-stages.log");
    var command =
        new ProcessBuilder(node.toString(), script.toString())
            .directory(work.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
    command.environment().put("TMPDIR", work.toString());
    command.environment().remove("DEBUG");
    command.environment().remove("PWDEBUG");
    var process = command.start();
    try {
      // Synthetic session cookies travel only on stdin, never in the command line or diagnostics.
      try (var in = process.getOutputStream()) {
        mapper.writeValue(
            in,
            Map.of(
                "playwright",
                playwright.toString(),
                "cookieName",
                StudioBrowserSession.COOKIE,
                "space",
                Long.toString(SPACE),
                "title",
                TITLE,
                "a",
                a,
                "b",
                b));
      }
      if (!process.waitFor(95, TimeUnit.SECONDS)) {
        fail("browser timed out at " + browserStatus(log));
      }
      assertEquals(0, process.exitValue(), () -> "browser failed at " + browserStatus(log));
      assertEquals("done", browserStatus(log));
    } finally {
      if (process.isAlive()) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
      }
    }
  }

  private static Path configured(String name) {
    String property = "kk-studio.it.ide." + name;
    String value = System.getProperty(property);
    assertNotNull(value, "missing -D" + property);
    assertTrue(!value.isBlank(), "empty -D" + property);
    return Path.of(value).toAbsolutePath().normalize();
  }

  private static String browserStatus(Path log) {
    try {
      String stage = "startup";
      String failure = "";
      for (String line : Files.readAllLines(log)) {
        if (line.matches("stage [a-z-]+")) {
          stage = line.substring(6);
        } else if (line.matches(
            "failure (Error|TimeoutError|AssertionError|TypeError|SyntaxError) [0-9]+:[0-9]+")) {
          failure = " (" + line.substring(8) + ")";
        }
      }
      return stage + failure;
    } catch (IOException ignored) {
      return "startup";
    }
  }
}
