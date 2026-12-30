package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceDirectory;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Single-node acceptance through the packaged Studio SPA, real Jetty and two browser sessions. */
@EnabledIfSystemProperty(named = "kk-studio.it.ide.studio-ui", matches = "true")
@TestPropertySource(properties = "server.address=127.0.0.1")
class ChatSpaceCollaborationAcceptanceTest extends WebPostgresTestSupport {
  @LocalServerPort private int port;
  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService spaces;
  @Autowired private ChatSpaceDirectory directory;
  @Autowired private ObjectMapper mapper;

  @Test
  void collaboratesOnOneDirectoryAndRecoversAfterDisconnect(@TempDir Path work) throws Exception {
    Path studio = configured("studio-dist");
    Path node = configured("node");
    Path playwright = configured("playwright-module");
    assertTrue(Files.isRegularFile(studio.resolve("index.html")), "built Studio index is missing");
    assertTrue(Files.isExecutable(node), "Node executable is missing");
    assertTrue(Files.exists(playwright), "Playwright module is missing");

    var owner = account("directory-owner");
    var member = account("directory-member");
    String title = "Shared directory acceptance";
    Long space = spaces.create(owner.id(), title).id();
    spaces.putMember(owner.id(), space, member.id(), Role.MEMBER);
    var group =
        directory.createGroup(
            owner.id(), space, new ChatSpaceDirectory.CreateGroup(null, "Original"));

    Path script = work.resolve("chat-space-collaboration.mjs");
    try (var in = getClass().getResourceAsStream("chat-space-collaboration.mjs")) {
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
                "base",
                "http://127.0.0.1:" + port,
                "playwright",
                playwright.toString(),
                "cookieName",
                StudioBrowserSession.COOKIE,
                "space",
                space.toString(),
                "title",
                title,
                "group",
                group.id().toString(),
                "owner",
                owner.browserConfig(),
                "member",
                member.browserConfig()));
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

  private BrowserAccount account(String name) {
    String password = UUID.randomUUID().toString();
    var user = accounts.create(name, password, StudioRole.USER);
    return new BrowserAccount(user.id(), accounts.login(name, password).token());
  }

  private record BrowserAccount(Long id, String token) {
    Map<String, String> browserConfig() {
      return Map.of("id", id.toString(), "token", token);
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
