package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;

import java.nio.file.Path;
import java.util.Map;

@EnabledIfSystemProperty(named = "kk-studio.it.ide.studio-ui", matches = "true")
class ChatSpaceScheduleConflictAcceptanceTest extends StudioNodeTestSupport {
  @Autowired private ChatSpaceService spaces;
  @Autowired private EnvironmentService environments;
  @Autowired private AgentService agents;
  @Autowired private ObjectMapper mapper;

  @Test
  void staleSaveKeepsDraftAndRefreshesTheOtherDevicesChange(@TempDir Path work) throws Exception {
    try (var peer = startPeer()) {
      assertNotEquals(first.getBean("nodeInstanceId"), peer.getBean("nodeInstanceId"));
      var a = login(first);
      var b = login(peer);
      assertEquals(a.user().id(), b.user().id());
      assertFalse(a.token().equals(b.token()), "devices must log in separately");
      Long owner = a.user().id();
      var space = spaces.create(owner, "Schedule conflict");
      var environment = new EnvironmentCreateDTO();
      environment.setName("schedule-fixture");
      environment.setDaemonConfig(new DaemonConfigDTO());
      ChatSpaceBrowser.run(
          work,
          mapper,
          "chat-space-schedule-conflict.mjs",
          Map.of(
              "cookieName", StudioBrowserSession.COOKIE,
              "a", "http://127.0.0.1:" + first.getWebServer().getPort(),
              "b", "http://127.0.0.1:" + peer.getWebServer().getPort(),
              "tokenA", a.token(),
              "tokenB", b.token(),
              "owner", owner.toString(),
              "space", space.id().toString(),
              "environmentId", environments.create(owner, environment).getId(),
              "agentId", agents.listAgents(owner).getFirst().getId().toString()));
    }
  }

  private static StudioAccountService.Login login(ServletWebServerApplicationContext node) {
    return node.getBean(StudioAccountService.class)
        .loginBrowser(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
  }
}
