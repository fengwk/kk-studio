package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;

import java.util.List;
import java.util.UUID;

class CollaborationContextTest {
  @Test
  void localFactsExcludeMutableNamesAndCatalogs() {
    UUID space = UUID.randomUUID();
    UUID session = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    var environment = EnvironmentId.of(UUID.randomUUID());
    var first =
        new CollaborationContext(
            space,
            "old-space",
            session,
            thread,
            new CurrentEnvironmentContext(
                environment,
                "old-environment",
                DaemonOperatingSystem.LINUX,
                null,
                null,
                null,
                null),
            "x86_64",
            "/work",
            List.of("old-mcp"),
            List.of("old-plugin"));
    var renamed =
        new CollaborationContext(
            space,
            "new-space",
            session,
            thread,
            new CurrentEnvironmentContext(
                environment,
                "new-environment",
                DaemonOperatingSystem.LINUX,
                null,
                null,
                null,
                null),
            "x86_64",
            "/work",
            List.of("new-mcp"),
            List.of("new-plugin"));
    assertEquals(first.localValues(), renamed.localValues());
    assertEquals(environment + " (linux/x86_64)", first.localValues().get("environment"));
    assertEquals(session.toString(), first.localValues().get("sessionId"));
    assertEquals(thread.toString(), first.localValues().get("threadId"));
    assertEquals("/work", first.localValues().get("cwd"));
    assertFalse(first.localValues().containsKey("chatSpace"));
    assertFalse(first.localValues().containsKey("plugins"));
    assertFalse(first.localValues().containsKey("mcpServers"));
  }
}
