package fun.fengwk.kkstudio.platform.harness.task;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;

import java.util.List;

class CollaborationContextTest {
  @Test
  void localFactsExcludeMutableNamesAndCatalogs() {
    Long space = nextTestId();
    Long session = nextTestId();
    Long thread = nextTestId();
    var environment = EnvironmentId.of(nextTestId());
    var first =
        new CollaborationContext(
            space,
            "old-space",
            session,
            thread,
            new CurrentEnvironmentContext(
                environment, "old-environment", DaemonOperatingSystem.LINUX),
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
                environment, "new-environment", DaemonOperatingSystem.LINUX),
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
