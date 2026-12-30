package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;

import java.nio.file.Path;
import java.util.Map;

/** One browser origin alternates between two independently initialized Studio deployments. */
@EnabledIfSystemProperty(named = "kk-studio.it.ide.studio-ui", matches = "true")
class ChatSpaceDeploymentIsolationAcceptanceTest extends IsolatedDeploymentTestSupport {
  private static final long SPACE = 50L;
  private static final String TITLE = "Sidebar isolation";

  @Autowired private ObjectMapper mapper;

  @Test
  void keepsSidebarWidthsSeparateForIdenticalAccountAndSpaceIds(@TempDir Path work)
      throws Exception {
    try (var second = startDeployment()) {
      var a = prepare(first);
      var b = prepare(second);
      assertNotEquals(a.get("deploymentId"), b.get("deploymentId"));
      assertEquals(a.get("id"), b.get("id"));
      ChatSpaceBrowser.run(
          work,
          mapper,
          "chat-space-deployment-isolation.mjs",
          Map.of(
              "cookieName", StudioBrowserSession.COOKIE,
              "space", Long.toString(SPACE),
              "title", TITLE,
              "a", a,
              "b", b));
    }
  }

  private static Map<String, String> prepare(ServletWebServerApplicationContext deployment) {
    var accounts = deployment.getBean(StudioAccountService.class);
    var login =
        accounts.loginBrowser(
            WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    var revisit =
        accounts.loginBrowser(
            WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    assertFalse(login.token().equals(revisit.token()), "each visit needs a fresh session");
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
        "token", login.token(),
        "revisitToken", revisit.token());
  }
}
