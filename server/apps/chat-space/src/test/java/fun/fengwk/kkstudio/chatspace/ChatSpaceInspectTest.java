package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;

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
  private final ChatSpaceAccess access = mock(ChatSpaceAccess.class);
  private final HarnessPlacementQuery harness = mock(HarnessPlacementQuery.class);
  private final ChatSpaceCanvases canvases = mock(ChatSpaceCanvases.class);
  private final ChatSpaceInspect inspect = new ChatSpaceInspect(jdbc, access, harness, canvases);

  /** Invalid and cross-space cursors must fail before any directory query can run. */
  @Test
  void rejectsUnknownOrMalformedCursorArgumentsBeforeQuerying() {
    assertInvalid(List.of("--space", UUID.randomUUID().toString()));
    assertInvalid(List.of("--cursor"));
    assertInvalid(List.of("--cursor", "not-a-cursor"));
    assertInvalid(List.of("--cursor", UUID.randomUUID() + ":GROUP:-:GROUP:-"));
    assertInvalid(List.of("--cursor", SPACE + ":SESSION:-:BRANCH:-"));
    assertInvalid(List.of("--cursor", SPACE + ":CANVAS:" + UUID.randomUUID() + ":GROUP:-"));
    verifyNoInteractions(jdbc, access, harness, canvases);
  }

  private void assertInvalid(List<String> args) {
    var result = inspect.execute(EXECUTION, args);
    assertEquals(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS, result.getErrorCode());
  }
}
