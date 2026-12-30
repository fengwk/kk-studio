package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceDirectory;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Two independent Studio nodes, one shared directory and three isolated browser sessions. */
@EnabledIfSystemProperty(named = "kk-studio.it.ide.studio-ui", matches = "true")
@TestPropertySource(properties = "server.address=127.0.0.1")
class ChatSpaceCollaborationAcceptanceTest extends DirectoryPeerTestSupport {
  @LocalServerPort private int port;

  @Autowired
  @Qualifier("nodeInstanceId")
  private UUID nodeId;

  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService spaces;
  @Autowired private ChatSpaceDirectory directory;
  @Autowired private ObjectMapper mapper;

  @Test
  void collaboratesOnOneDirectoryAndRecoversAfterDisconnect(@TempDir Path work) throws Exception {
    try (var peer = startPeer()) {
      UUID peerId = peer.getBean("nodeInstanceId", UUID.class);
      assertNotEquals(nodeId, peerId);
      var listening = new CountDownLatch(1);
      peer.getBean(NotificationBus.class)
          .subscribe(ChatSpaceNotifications.CHANNEL, ignored -> {}, listening::countDown);
      assertTrue(listening.await(10, TimeUnit.SECONDS), "peer LISTEN was not ready");
      var a = new Endpoint(port, nodeId);
      var b = new Endpoint(peer.getWebServer().getPort(), peerId);
      ChatSpaceBrowser.run(work, mapper, "chat-space-collaboration.mjs", fixture(a, b));
    }
  }

  private BrowserConfig fixture(Endpoint a, Endpoint b) {
    String ownerPassword = UUID.randomUUID().toString();
    String memberPassword = UUID.randomUUID().toString();
    Long ownerId = accounts.create("directory-owner", ownerPassword, StudioRole.USER).id();
    Long memberId = accounts.create("directory-member", memberPassword, StudioRole.USER).id();
    String title = "Shared directory acceptance";
    Long space = spaces.create(ownerId, title).id();
    spaces.putMember(ownerId, space, memberId, Role.MEMBER);
    var group =
        directory.createGroup(ownerId, space, new ChatSpaceDirectory.CreateGroup(null, "Original"));
    var owner = login("directory-owner", ownerPassword);
    var member = login("directory-member", memberPassword);
    var otherDevice = login("directory-member", memberPassword);
    assertEquals(member.id(), otherDevice.id());
    assertFalse(
        member.token().equals(otherDevice.token()), "member devices must log in separately");
    return new BrowserConfig(
        a,
        b,
        StudioBrowserSession.COOKIE,
        space.toString(),
        title,
        group.id().toString(),
        owner,
        member,
        otherDevice);
  }

  private BrowserSession login(String name, String password) {
    var login = accounts.loginBrowser(name, password);
    return new BrowserSession(login.user().id().toString(), login.token());
  }

  private record BrowserSession(String id, String token) {}

  private record Endpoint(String origin, UUID nodeId) {
    Endpoint(int port, UUID nodeId) {
      this("http://127.0.0.1:" + port, nodeId);
    }
  }

  private record BrowserConfig(
      Endpoint a,
      Endpoint b,
      String cookieName,
      String space,
      String title,
      String group,
      BrowserSession owner,
      BrowserSession member,
      BrowserSession otherDevice) {}
}
