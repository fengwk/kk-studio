package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;

import java.util.List;
import java.util.UUID;

class ChatSpaceInspectTest {
  private static final UUID SPACE = UUID.randomUUID();
  private static final Execution EXECUTION =
      new Execution(
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          SPACE,
          UUID.randomUUID(),
          "/workspace/project");
  private final JdbcClient jdbc = mock(JdbcClient.class);
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final HarnessPlacementQuery harness = mock(HarnessPlacementQuery.class);
  private final ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);
  private final ChatSpaceInspect inspect = new ChatSpaceInspect(jdbc, access, harness, workspaces);

  /** Invalid and cross-space cursors must fail before any directory query can run. */
  @Test
  void rejectsUnknownOrMalformedCursorArgumentsBeforeQuerying() {
    assertInvalid(List.of("--space", UUID.randomUUID().toString()));
    assertInvalid(List.of("--cursor"));
    assertInvalid(List.of("--cursor", "not-a-cursor"));
    assertInvalid(List.of("--cursor", UUID.randomUUID() + ":GROUP:-:GROUP:-"));
    assertInvalid(List.of("--cursor", SPACE + ":SESSION:-:BRANCH:-"));
    assertInvalid(List.of("--cursor", SPACE + ":SESSION:" + UUID.randomUUID() + ":GROUP:-"));
    assertInvalid(List.of("--cursor", SPACE + ":THREAD:" + UUID.randomUUID() + ":GROUP:-"));
    assertInvalid(List.of("--cursor", SPACE + ":UNKNOWN:" + UUID.randomUUID() + ":GROUP:-"));
    verifyNoInteractions(jdbc, access, harness);
  }

  private void assertInvalid(List<String> args) {
    var result = inspect.execute(EXECUTION, args);
    assertEquals(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS, result.getErrorCode());
  }
}
