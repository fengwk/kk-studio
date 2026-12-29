package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;

import java.util.UUID;

class CollaborationContextTest {
  @Test
  void renderedFactsExcludeNamesAndIds() {
    var environment = EnvironmentId.of(UUID.randomUUID());
    var first =
        new CollaborationContext(
            new CurrentEnvironmentContext(
                environment, "old-environment", DaemonOperatingSystem.LINUX),
            "x86_64",
            "/work");
    var renamed =
        new CollaborationContext(
            new CurrentEnvironmentContext(
                environment, "new-environment", DaemonOperatingSystem.LINUX),
            "x86_64",
            "/work");
    assertEquals(AgentPromptComposer.environment(first), AgentPromptComposer.environment(renamed));
    assertEquals(
        "<environment os=\"linux\" arch=\"x86_64\" cwd=\"/work\"/>",
        AgentPromptComposer.environment(first));
  }
}
