package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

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

import java.io.IOException;
import java.nio.file.Files;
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
    Path studio = configured("studio-dist");
    assertTrue(Files.isRegularFile(studio.resolve("index.html")), "built Studio index is missing");
    try (var peer = startPeer()) {
      UUID peerId = peer.getBean("nodeInstanceId", UUID.class);
      assertNotEquals(nodeId, peerId);
      var listening = new CountDownLatch(1);
      peer.getBean(NotificationBus.class)
          .subscribe(ChatSpaceNotifications.CHANNEL, ignored -> {}, listening::countDown);
      assertTrue(listening.await(10, TimeUnit.SECONDS), "peer LISTEN was not ready");
      var a = new Endpoint(port, nodeId);
      var b = new Endpoint(peer.getWebServer().getPort(), peerId);
      runBrowser(work, fixture(a, b));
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

  private void runBrowser(Path work, BrowserConfig config) throws Exception {
    Path node = configured("node");
    Path playwright = configured("playwright-module");
    assertTrue(Files.isExecutable(node), "Node executable is missing");
    assertTrue(Files.exists(playwright), "Playwright module is missing");
    Path script = work.resolve("chat-space-collaboration.mjs");
    try (var in = getClass().getResourceAsStream("chat-space-collaboration.mjs")) {
      assertNotNull(in, "browser acceptance resource is missing");
      Files.copy(in, script);
    }
    Path log = work.resolve("browser-stages.log");
    var command =
        new ProcessBuilder(node.toString(), script.toString(), playwright.toString())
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
        mapper.writeValue(in, config);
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
