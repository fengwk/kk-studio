package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

class ChatSpaceInspectTest {
  private static final UUID SPACE = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID ROOT_SESSION = UUID.randomUUID();
  private static final UUID CHILD_SESSION = UUID.randomUUID();
  private static final UUID ROOT_THREAD = UUID.randomUUID();
  private static final UUID ENVIRONMENT = UUID.randomUUID();
  private static final Execution EXECUTION =
      new Execution(
          UUID.randomUUID(),
          ACTOR,
          CHILD_SESSION,
          ROOT_SESSION,
          ROOT_THREAD,
          SPACE,
          ENVIRONMENT,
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

  @Test
  @SuppressWarnings("unchecked")
  void internalChildInspectsPublicRootSessionWithoutUsingChildSessionPlacement() {
    when(access.visiblePlacement(ACTOR, ROOT_SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, "/workspace/project")));
    when(workspaces.find(ROOT_THREAD))
        .thenReturn(
            Optional.of(
                new ThreadWorkspaces.Directory(
                    ROOT_SESSION, ENVIRONMENT, WorkspaceMode.EXISTING, "/workspace/project")));
    JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class);
    JdbcClient.MappedQuerySpec<String> query = mock(JdbcClient.MappedQuerySpec.class);
    when(jdbc.sql(anyString())).thenReturn(statement);
    when(statement.param(anyString(), any())).thenReturn(statement);
    when(statement.query(String.class)).thenReturn(query);
    when(query.single()).thenReturn("Public");

    var result =
        inspect.execute(
            EXECUTION, List.of("--cursor", SPACE + ":SESSION:" + ROOT_SESSION + ":THREAD:-"));

    assertFalse(result.hasErrorCode(), result::toString);
    verify(access, never()).visiblePlacement(ACTOR, CHILD_SESSION);
  }

  private void assertInvalid(List<String> args) {
    var result = inspect.execute(EXECUTION, args);
    assertEquals(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS, result.getErrorCode());
  }
}
