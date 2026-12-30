package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.chatspace.ChatSpaceWorkspaces.Resolved;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceRebuildPreviewDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Change;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Execution-scoped access to public workspaces. Host I/O stays outside the admission snapshots. */
@Service
final class ExecutionWorkspaces {
  private final ChatSpaceWorkspaces workspaces;
  private final ChatSpaceMerges merges;

  ExecutionWorkspaces(ChatSpaceWorkspaces workspaces, ChatSpaceMerges merges) {
    this.workspaces = workspaces;
    this.merges = merges;
  }

  ChatSpaceThreadWorkspaceDTO inspect(
      Execution execution, @Nullable Long executionId, Long thread) {
    var target = target(execution, executionId, thread);
    return workspaces.statusOf(target, execution.actor(), execution.space());
  }

  ChatSpaceWorkspaceCheckpointDTO checkpoint(
      Execution execution, @Nullable Long executionId, Long thread, Long entry) {
    return workspaces.checkpointOf(target(execution, executionId, thread, entry), entry);
  }

  record Diff(String fromCommit, String toCommit, List<Change> changes) {}

  Optional<Diff> diff(
      Execution execution, @Nullable Long executionId, Long thread, Long from, Long to) {
    var target = target(execution, executionId, thread, from, to);
    String fromCommit = workspaces.commitFor(target, from).orElse(null);
    String toCommit = workspaces.commitFor(target, to).orElse(null);
    if (fromCommit == null || toCommit == null) {
      return Optional.empty();
    }
    return Optional.of(
        new Diff(fromCommit, toCommit, workspaces.diffCommits(target, fromCommit, toCommit)));
  }

  private Resolved target(
      Execution execution, @Nullable Long executionId, Long thread, Long... turnEnds) {
    requireScope(execution, executionId);
    var target = workspaces.requireVisible(execution.actor(), execution.space(), thread);
    if (turnEnds.length != 0 && !workspaces.hasTurnEndsOnPath(target, turnEnds)) {
      throw DomainException.validation("entry", "Expected turn ends on the target Thread path");
    }
    return target;
  }

  Optional<ChatSpaceMergeDTO> merge(
      Execution execution,
      @Nullable Long executionId,
      Long target,
      UUID key,
      ChatSpaceMergeCreateDTO request) {
    return admitWrite(execution, executionId)
        .map(
            recheck ->
                merges.start(execution.actor(), execution.space(), target, key, request, recheck));
  }

  Optional<ChatSpaceWorkspaceRebuildPreviewDTO> preview(
      Execution execution, @Nullable Long executionId, Long thread) {
    return admitWrite(execution, executionId)
        .map(recheck -> workspaces.preview(execution.actor(), execution.space(), thread, recheck));
  }

  Optional<ChatSpaceThreadWorkspaceDTO> rebuild(
      Execution execution, @Nullable Long executionId, Long thread, UUID token) {
    return admitWrite(execution, executionId)
        .map(
            recheck ->
                workspaces.rebuild(execution.actor(), execution.space(), thread, token, recheck));
  }

  // Check before replay or host probes, then re-read live grants under the product locks.
  private Optional<Runnable> admitWrite(Execution execution, @Nullable Long executionId) {
    if (!workspaces.validExecutionScope(execution, executionId)) {
      return Optional.empty();
    }
    return Optional.of(() -> requireScope(execution, executionId));
  }

  private void requireScope(Execution execution, @Nullable Long executionId) {
    if (!workspaces.validExecutionScope(execution, executionId)) {
      throw DomainException.forbidden("EXECUTION_FORBIDDEN", "Execution is no longer authorized");
    }
  }
}
