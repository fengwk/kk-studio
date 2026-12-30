package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Change;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

class WorkspaceOperationsTest {
  private static final Long EXECUTION_ID = ChatSpaceTestIds.nextId();
  private static final Long THREAD = ChatSpaceTestIds.nextId();
  private static final Long ENTRY = ChatSpaceTestIds.nextId();
  private static final Long FROM = ChatSpaceTestIds.nextId();
  private static final Long TO = ChatSpaceTestIds.nextId();

  private final ChatSpaceWorkspaces workspaces = mock(ChatSpaceWorkspaces.class);
  private final ChatSpaceMerges merges = mock(ChatSpaceMerges.class);
  private final ExecutionWorkspaces service = new ExecutionWorkspaces(workspaces, merges);
  private final ObjectMapper json = new ObjectMapper();
  private final WorkspaceInspectOperation inspect = new WorkspaceInspectOperation(service, json);
  private final WorkspaceCheckpointOperation checkpoint =
      new WorkspaceCheckpointOperation(service, json);
  private final WorkspaceDiffOperation diff = new WorkspaceDiffOperation(service, json);
  private final Execution execution =
      new Execution(
          ChatSpaceTestIds.nextId(),
          ChatSpaceTestIds.nextId(),
          ChatSpaceTestIds.nextId(),
          ChatSpaceTestIds.nextId(),
          ChatSpaceTestIds.nextId(),
          ChatSpaceTestIds.nextId(),
          ChatSpaceTestIds.nextId(),
          "/cwd",
          null);
  private final ChatSpaceWorkspaces.Resolved resolved =
      new ChatSpaceWorkspaces.Resolved(
          THREAD,
          ChatSpaceTestIds.nextId(),
          ChatSpaceTestIds.nextId(),
          WorkspaceMode.MANAGED,
          "/managed");

  @Test
  void omittedThreadUsesRootAndRebuildRequiresExplicitTarget() {
    assertEquals(THREAD, WorkspaceOperationArgs.inspect(List.of(), THREAD));
    assertEquals(
        new WorkspaceOperationArgs.Checkpoint(THREAD, ENTRY),
        WorkspaceOperationArgs.checkpoint(List.of("--entry", ENTRY.toString()), THREAD));
    assertEquals(
        new WorkspaceOperationArgs.Diff(THREAD, FROM, TO),
        WorkspaceOperationArgs.diff(
            List.of("--to", TO.toString(), "--from", FROM.toString()), THREAD));
    assertEquals(null, WorkspaceOperationArgs.rebuild(List.of()));
    assertEquals(
        null, WorkspaceOperationArgs.rebuild(List.of(THREAD.toString(), "--confirmation", "true")));
  }

  @Test
  void mergeRequiresLiveScopeAndPassesBothHeadsAndKeyToWebService() {
    var merge = new WorkspaceMergeOperation(service, json);
    UUID key = UUID.randomUUID();
    var args =
        List.of(
            "--to",
            TO.toString(),
            "--message",
            "merge changes",
            "--from",
            FROM.toString(),
            "--to-head",
            ENTRY.toString(),
            "--key",
            key.toString(),
            "--from-head",
            "12");
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        merge.execute(execution, EXECUTION_ID, args, "inv").getErrorCode());
    verify(merges, never()).start(any(), any(), any(), any(), any(), any());
    when(workspaces.validExecutionScope(execution, EXECUTION_ID)).thenReturn(true);
    when(merges.start(any(), any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("unknown"));
    assertThrows(
        IllegalStateException.class, () -> merge.execute(execution, EXECUTION_ID, args, "inv"));
    verify(merges)
        .start(
            eq(execution.actor()),
            eq(execution.space()),
            eq(TO),
            eq(key),
            eq(new ChatSpaceMergeCreateDTO(FROM, 12L, ENTRY, "merge changes")),
            any());
  }

  @Test
  void malformedFlagsUnknownFlagsDuplicatesAndNonCanonicalIdsAreInvalid() throws Exception {
    List<List<String>> inspectBad =
        List.of(
            List.of("0"),
            List.of("--thread"),
            List.of(THREAD.toString(), THREAD.toString()),
            List.of("0" + THREAD),
            List.of(THREAD.toString(), "--extra", "x"),
            List.of("--entry", THREAD.toString()));
    for (List<String> args : inspectBad) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          inspect.execute(execution, EXECUTION_ID, args, "inv").getErrorCode(),
          String.valueOf(args));
    }

    List<List<String>> checkpointBad =
        List.of(
            List.of(THREAD.toString()),
            List.of(THREAD.toString(), "--thread", ENTRY.toString()),
            List.of(THREAD.toString(), "--entry", "9223372036854775808"));
    for (List<String> args : checkpointBad) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          checkpoint.execute(execution, EXECUTION_ID, args, "inv").getErrorCode(),
          String.valueOf(args));
    }

    List<List<String>> diffBad =
        List.of(
            List.of(THREAD.toString(), "--from", FROM.toString()),
            List.of(THREAD.toString(), "--from", FROM.toString(), "--to", "noncanonical"),
            List.of(THREAD.toString(), "--to", TO.toString(), "--to", FROM.toString()));
    for (List<String> args : diffBad) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          diff.execute(execution, EXECUTION_ID, args, "inv").getErrorCode(),
          String.valueOf(args));
    }
    verify(workspaces, never()).validExecutionScope(any(), any());

    // Positional thread is accepted and produces the checkpoint JSON.
    when(workspaces.validExecutionScope(execution, EXECUTION_ID)).thenReturn(true);
    when(workspaces.requireVisible(execution.actor(), execution.space(), THREAD))
        .thenReturn(resolved);
    when(workspaces.hasTurnEndsOnPath(resolved, ENTRY)).thenReturn(true);
    when(workspaces.checkpointOf(resolved, ENTRY))
        .thenReturn(new ChatSpaceWorkspaceCheckpointDTO("sha", null));
    ExecutionResult reordered =
        checkpoint.execute(
            execution,
            EXECUTION_ID,
            List.of(THREAD.toString(), "--entry", ENTRY.toString()),
            "inv");
    assertEquals("sha", json.readTree(reordered.getResultJson()).get("commit").asString());
  }

  @Test
  void crossSpaceOrOverDelegatedExecutionsAreForbiddenBeforeTouchingWorkspace() {
    when(workspaces.validExecutionScope(execution, EXECUTION_ID)).thenReturn(false);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        inspect.execute(execution, EXECUTION_ID, List.of(THREAD.toString()), "inv").getErrorCode());

    verify(workspaces, never()).requireVisible(any(), any(), any());
    when(workspaces.validExecutionScope(execution, EXECUTION_ID)).thenReturn(true);
    when(workspaces.requireVisible(execution.actor(), execution.space(), THREAD))
        .thenThrow(DomainException.notFound("thread"));
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        inspect.execute(execution, EXECUTION_ID, List.of(THREAD.toString()), "inv").getErrorCode());
    verify(workspaces, never()).statusOf(any(), any(), any());
  }

  @Test
  void inspectAndCheckpointReturnExplicitStatusesWithoutFabrication() throws Exception {
    when(workspaces.validExecutionScope(execution, EXECUTION_ID)).thenReturn(true);
    when(workspaces.requireVisible(execution.actor(), execution.space(), THREAD))
        .thenReturn(resolved);
    when(workspaces.statusOf(resolved, execution.actor(), execution.space()))
        .thenReturn(
            new ChatSpaceThreadWorkspaceDTO(
                WorkspaceMode.MANAGED, "/managed", null, "ENVIRONMENT_OFFLINE", false));
    ExecutionResult inspected =
        inspect.execute(execution, EXECUTION_ID, List.of(THREAD.toString()), "inv");
    JsonNode node = json.readTree(inspected.getResultJson());
    assertEquals("MANAGED", node.get("mode").asString());
    assertTrue(node.get("commit").isNull());
    assertEquals("ENVIRONMENT_OFFLINE", node.get("unavailableReason").asString());

    when(workspaces.hasTurnEndsOnPath(resolved, ENTRY)).thenReturn(false);
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        checkpoint
            .execute(
                execution,
                EXECUTION_ID,
                List.of(THREAD.toString(), "--entry", ENTRY.toString()),
                "inv")
            .getErrorCode());
    verify(workspaces, never()).checkpointOf(resolved, ENTRY);

    when(workspaces.hasTurnEndsOnPath(resolved, ENTRY)).thenReturn(true);
    when(workspaces.checkpointOf(resolved, ENTRY))
        .thenReturn(
            new ChatSpaceWorkspaceCheckpointDTO(null, ChatSpaceWorkspaces.COMMIT_UNAVAILABLE));
    ExecutionResult missed =
        checkpoint.execute(
            execution,
            EXECUTION_ID,
            List.of(THREAD.toString(), "--entry", ENTRY.toString()),
            "inv");
    JsonNode missedNode = json.readTree(missed.getResultJson());
    assertTrue(missedNode.get("commit").isNull());
    assertEquals("WORKSPACE_COMMIT_UNAVAILABLE", missedNode.get("unavailableReason").asString());
  }

  @Test
  void diffResolvesBothEndEntriesToStoredCommitsAndNeverGuessesMissingOnes() throws Exception {
    when(workspaces.validExecutionScope(execution, EXECUTION_ID)).thenReturn(true);
    when(workspaces.requireVisible(execution.actor(), execution.space(), THREAD))
        .thenReturn(resolved);
    List<String> args =
        List.of(THREAD.toString(), "--from", FROM.toString(), "--to", TO.toString());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        diff.execute(execution, EXECUTION_ID, args, "inv").getErrorCode());
    verify(workspaces, never()).commitFor(any(), any());
    when(workspaces.hasTurnEndsOnPath(resolved, FROM, TO)).thenReturn(true);
    when(workspaces.commitFor(resolved, FROM)).thenReturn(Optional.empty());
    when(workspaces.commitFor(resolved, TO)).thenReturn(Optional.of("to-sha"));
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        diff.execute(execution, EXECUTION_ID, args, "inv").getErrorCode());
    verify(workspaces, never()).diffCommits(any(), any(), any());

    when(workspaces.commitFor(resolved, FROM)).thenReturn(Optional.of("from-sha"));
    when(workspaces.diffCommits(resolved, "from-sha", "to-sha"))
        .thenReturn(List.of(new Change("src/a.txt", "MODIFIED")));
    ExecutionResult result = diff.execute(execution, EXECUTION_ID, args, "inv");
    JsonNode node = json.readTree(result.getResultJson());
    assertEquals("from-sha", node.get("fromCommit").asString());
    assertEquals("to-sha", node.get("toCommit").asString());
    assertEquals("src/a.txt", node.get("changes").get(0).get("path").asString());
    assertEquals("MODIFIED", node.get("changes").get(0).get("kind").asString());
    assertFalse(node.toString().isEmpty());

    when(workspaces.diffCommits(resolved, "from-sha", "to-sha"))
        .thenThrow(
            DomainException.conflict("WORKSPACE_COMMIT_UNAVAILABLE", "private host diagnostic"));
    var rejected =
        json.readTree(diff.execute(execution, EXECUTION_ID, args, "inv").getResultJson());
    assertEquals("WORKSPACE_COMMIT_UNAVAILABLE", rejected.path("code").asString());
    assertEquals("NOT_STARTED", rejected.path("outcome").asString());
  }
}
