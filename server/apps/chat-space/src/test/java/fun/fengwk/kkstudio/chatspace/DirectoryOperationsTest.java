package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.util.List;
import java.util.Optional;

class DirectoryOperationsTest {
  private final ChatSpaceDirectory directory = mock(ChatSpaceDirectory.class);
  private final ChatSpaceSessions sessions = mock(ChatSpaceSessions.class);
  private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
  private final SimpleTransactionStatus status = new SimpleTransactionStatus();
  private final ExecutionLookup lookup = mock(ExecutionLookup.class);
  private final ObjectMapper json = new ObjectMapper();
  private final Long executionId = ChatSpaceTestIds.nextId();
  private final Long sessionId = ChatSpaceTestIds.nextId();
  private final Long group = ChatSpaceTestIds.nextId();
  private final Execution execution =
      new Execution(
          ChatSpaceTestIds.nextId(),
          ChatSpaceTestIds.nextId(),
          sessionId,
          sessionId,
          ChatSpaceTestIds.nextId(),
          ChatSpaceTestIds.nextId(),
          ChatSpaceTestIds.nextId(),
          "/work",
          null);
  private final DirectoryOperations operations =
      new DirectoryOperations(
          new ExecutionTransactions(
              manager, lookup, directory, sessions, mock(ChatSpaceSchedules.class)),
          json);

  DirectoryOperationsTest() {
    when(manager.getTransaction(any())).thenReturn(status);
    when(lookup.find(executionId)).thenReturn(Optional.of(execution));
  }

  @Test
  void moveUsesExecutionIdentityAndExactDecimalIds() {
    Long anchor = ChatSpaceTestIds.nextId();
    var result =
        operations
            .sessionMove()
            .execute(
                execution,
                executionId,
                List.of(
                    sessionId.toString(),
                    "--after",
                    anchor.toString(),
                    "--expect-parent",
                    "root",
                    "--to",
                    group.toString()),
                "op");
    verify(directory)
        .moveSession(
            execution.actor(),
            execution.space(),
            new ChatSpaceDirectory.Move(sessionId, group, null, null, anchor));
    assertEquals("{\"sessionId\":\"" + sessionId + "\"}", result.getResultJson());
  }

  @Test
  void malformedOrIncompleteMovesNeverDispatch() {
    for (var args :
        List.of(
            List.of("01", "--to", "root", "--expect-parent", "root"),
            List.of("1", "--to", "root"),
            List.of("1", "--to", "root", "--expect-parent", "0"),
            List.of(
                "1", "--to", "root", "--expect-parent", "root", "--after", "2", "--before", "3"),
            List.of("1", "--to", "root", "--expect-parent", "root", "--to", "2"))) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          operations.groupMove().execute(execution, executionId, args, "op").getErrorCode());
    }
    verifyNoInteractions(directory, sessions);
  }

  @Test
  void missingExecutionPrecedesSyntaxAndRevokedSnapshotNeverReadsTrash() {
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.groupMove().execute(execution, List.of()).getErrorCode());
    when(lookup.find(executionId)).thenReturn(Optional.empty());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.trashList().execute(execution, executionId, List.of(), "op").getErrorCode());
    verify(lookup).find(executionId);
    verifyNoInteractions(directory, sessions);
  }

  @Test
  void serviceFailureIsNotReportedAsMalformedArgumentsOrRevocation() {
    var failure = new IllegalArgumentException("create failed");
    when(directory.createGroup(any(), any(), any())).thenThrow(failure);
    assertEquals(
        failure,
        assertThrows(
            IllegalArgumentException.class,
            () ->
                operations
                    .groupCreate()
                    .execute(execution, executionId, List.of("--name", "group"), "op")));
    verify(manager).rollback(status);
    verify(lookup).find(executionId);
  }

  @Test
  void lateRevocationRollsBackMutation() {
    when(lookup.find(executionId)).thenReturn(Optional.of(execution)).thenReturn(Optional.empty());
    var failed =
        operations.groupRemove().execute(execution, executionId, List.of(group.toString()), "op");
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, failed.getErrorCode());
    verify(directory).deleteGroup(execution.actor(), execution.space(), group);
    assertTrue(status.isRollbackOnly());
  }

  @Test
  void noTokenOnlyInspectsAndCannotMintAConfirmation() {
    when(sessions.inspectDelete(execution.actor(), execution.space(), sessionId))
        .thenReturn(new ChatSpaceSessions.DeleteScope(List.of(), List.of()));
    var reply =
        operations
            .trashDelete()
            .execute(execution, executionId, List.of(sessionId.toString()), "op");
    var node = json.readTree(reply.getResultJson());
    assertTrue(node.get("confirmationRequired").asBoolean());
    assertTrue(node.get("confirmation") == null);
  }
}
