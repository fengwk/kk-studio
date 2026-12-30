package fun.fengwk.kkstudio.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.CliConfirmations;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.util.List;
import java.util.Optional;

class DirectoryOperationsTest {
  private final SpaceDirectory directory = mock(SpaceDirectory.class);
  private final SpaceSessions sessions = mock(SpaceSessions.class);
  private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
  private final SimpleTransactionStatus status = new SimpleTransactionStatus();
  private final ExecutionLookup lookup = mock(ExecutionLookup.class);
  private final ObjectMapper json = new ObjectMapper();
  private final Long executionId = SpaceTestIds.nextId();
  private final Long sessionId = SpaceTestIds.nextId();
  private final Long folder = SpaceTestIds.nextId();
  private final Execution execution =
      new Execution(
          SpaceTestIds.nextId(),
          SpaceTestIds.nextId(),
          sessionId,
          sessionId,
          SpaceTestIds.nextId(),
          SpaceTestIds.nextId(),
          SpaceTestIds.nextId(),
          "/work",
          SpaceTestIds.nextId());
  private final ExecutionTransactions transactions =
      new ExecutionTransactions(manager, directory, sessions, mock(Schedules.class));
  private static final String TOKEN = "030ffd47-e844-4be3-88d5-112287a53c40";
  private final CliConfirmations confirmations = mock(CliConfirmations.class);
  private final DirectoryOperations operations =
      new DirectoryOperations(transactions, json, confirmations);
  private final ExecutionOperations handler =
      new ExecutionOperations(
          ExecutionTestRequests.grants("ORGANIZE", "DELETE", "COLLABORATE"),
          lookup,
          List.of(
              new ExecutionThreadRenameOperation(transactions, json),
              operations.sessionMove(),
              operations.folderMove(),
              operations.folderCreate(),
              operations.folderRemove()));
  private final EnvironmentId source = EnvironmentId.of(execution.environment());

  private ExecutionResult dispatch(String name, List<String> args) {
    return handler.handle(
        source,
        "op",
        ExecutionCall.newBuilder()
            .setOperation(name)
            .setExecution(
                ExecutionIdentity.newBuilder()
                    .setExecutionId(executionId)
                    .setControlId(execution.controlId())
                    .setCwd(execution.cwd()))
            .addAllArgs(args)
            .build());
  }

  DirectoryOperationsTest() {
    when(manager.getTransaction(any())).thenReturn(status);
    when(lookup.find(executionId)).thenReturn(Optional.of(execution));
  }

  @Test
  void renameBranchUsesActorAndSpaceFromExecutionAndRequiresOriginal() {
    Long id = SpaceTestIds.nextId();
    dispatch("thread.rename", List.of(id.toString(), "--name", "new"));
    verifyNoInteractions(sessions);
    var result =
        dispatch("thread.rename", List.of(id.toString(), "--name", "new", "--expect-name", "old"));
    verify(sessions)
        .renameBranch(
            execution.actor(), execution.space(), new SpaceDirectory.Rename(id, "new", "old"));
    assertEquals("{\"threadId\":\"" + id + "\"}", result.getResultJson());
  }

  @Test
  void moveUsesExecutionIdentityAndExactDecimalIds() {
    Long anchor = SpaceTestIds.nextId();
    var result =
        dispatch(
            "session.move",
            List.of(
                sessionId.toString(),
                "--after",
                anchor.toString(),
                "--expect-parent",
                "root",
                "--to",
                folder.toString()));
    verify(directory)
        .moveSession(
            execution.actor(),
            execution.space(),
            new SpaceDirectory.Move(sessionId, folder, null, null, anchor));
    assertEquals("{\"sessionId\":\"" + sessionId + "\"}", result.getResultJson());
  }

  @Test
  void invalidAndForgedConfirmationCannotRemoveFolder() {
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        dispatch("folder.remove", List.of(folder.toString(), "--confirmation", "invalid"))
            .getErrorCode());
    verifyNoInteractions(directory, confirmations);
    when(directory.lockFolderDeletion(execution.actor(), execution.space(), folder))
        .thenReturn("folder");
    var action =
        new CliConfirmations.Action(
            execution.actor(), executionId, "folder.remove", folder, "folder", null, null, null);
    doThrow(DomainException.notFound("confirmation")).when(confirmations).consume(action, TOKEN);
    var result = dispatch("folder.remove", List.of(folder.toString(), "--confirmation", TOKEN));
    verify(confirmations).consume(action, TOKEN);
    verify(directory, times(0)).deleteFolder(any(), any(), any());
    assertTrue(!result.getResultJson().contains(TOKEN));
  }

  @Test
  void explicitSpaceNeverOverridesActor() {
    when(directory.lockFolderDeletion(execution.actor(), 91L, folder)).thenReturn("folder");
    var action =
        new CliConfirmations.Action(
            execution.actor(), executionId, "folder.remove", folder, "folder", null, null, null);
    var pending = new CliConfirmations.Pending(true, "id", "/confirm-cli/id");
    when(confirmations.request(action)).thenReturn(pending);
    var result = dispatch("folder.remove", List.of(folder.toString(), "--space", "91"));
    assertEquals(json.writeValueAsString(pending), result.getResultJson());
    verify(directory, times(0)).deleteFolder(execution.actor(), 91L, folder);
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
          dispatch("folder.move", args).getErrorCode());
    }
    verifyNoInteractions(directory, sessions);
  }

  @Test
  void missingExecutionPrecedesSyntaxAndRevokedSnapshotNeverMutatesDirectory() {
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        handler
            .handle(source, ExecutionCall.newBuilder().setOperation("folder.move").build())
            .getErrorCode());
    verifyNoInteractions(lookup);
    when(lookup.find(executionId)).thenReturn(Optional.of(execution)).thenReturn(Optional.empty());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        dispatch("folder.remove", List.of(folder.toString())).getErrorCode());
    verify(lookup, times(2)).find(executionId);
    verifyNoInteractions(directory, sessions);
  }

  @Test
  void serviceFailureIsNotReportedAsMalformedArgumentsOrRevocation() {
    var failure = new IllegalArgumentException("create failed");
    when(directory.createFolder(any(), any(), any())).thenThrow(failure);
    assertEquals(
        failure,
        assertThrows(
            IllegalArgumentException.class,
            () -> dispatch("folder.create", List.of("--name", "folder"))));
    verify(manager).rollback(status);
    verify(lookup, times(2)).find(executionId);
  }

  @Test
  void lateRevocationRollsBackMutation() {
    when(lookup.find(executionId))
        .thenReturn(Optional.of(execution))
        .thenReturn(Optional.of(execution))
        .thenReturn(Optional.of(execution))
        .thenReturn(Optional.empty());
    when(directory.lockFolderDeletion(execution.actor(), execution.space(), folder))
        .thenReturn("folder");
    var failed = dispatch("folder.remove", List.of(folder.toString(), "--confirmation", TOKEN));
    verify(lookup, times(4)).find(executionId);
    verify(confirmations)
        .consume(
            new CliConfirmations.Action(
                execution.actor(),
                executionId,
                "folder.remove",
                folder,
                "folder",
                null,
                null,
                null),
            TOKEN);
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, failed.getErrorCode());
    verify(directory).deleteFolder(execution.actor(), execution.space(), folder);
    assertTrue(status.isRollbackOnly());
  }
}
