package fun.fengwk.kkstudio.studio;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Target;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.ReadOnlySnapshots;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** workspace.compare SOURCE --head SOURCE_HEAD. Never submits a new turn. */
@Component
class WorkspaceCompareOperation implements ExecutionOperations.Operation {
  private final ChatSpaceWorkspaces workspaces;
  private final ReadOnlySnapshots snapshots;
  private final WorkspaceMergeMaterials materials;
  private final ObjectMapper json;

  WorkspaceCompareOperation(
      ChatSpaceWorkspaces workspaces,
      ReadOnlySnapshots snapshots,
      WorkspaceMergeMaterials materials,
      ObjectMapper json) {
    this.workspaces = workspaces;
    this.snapshots = snapshots;
    this.materials = materials;
    this.json = json;
  }

  @Override
  public String name() {
    return "workspace.compare";
  }

  @Override
  public ExecutionResult execute(ExecutionRequest input) {
    var request = WorkspaceOperationArgs.compare(input.args());
    var execution = input.execution();
    if (request == null
        || request.source().equals(execution.rootThread())
        || input.invocationId() == null
        || input.invocationId().isBlank()) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    try {
      var cut = workspaces.comparisonCut(input, request);
      String key =
          name()
              + ":"
              + input.executionId()
              + ":"
              + execution.controlId()
              + ":"
              + execution.rootThread()
              + ":"
              + cut.targetHead()
              + ":"
              + request.source()
              + ":"
              + request.head()
              + ":"
              + input.invocationId();
      String source =
          snapshots.capture(
              new Target(cut.host(), execution.rootSession(), request.source()),
              key("source", key));
      String target =
          snapshots.capture(
              new Target(cut.host(), execution.rootSession(), execution.rootThread()),
              key("target", key));
      recheck(input, request, cut);
      var result =
          materials.prepare(
              execution.tempTarget(),
              cut.host(),
              request.source(),
              request.head(),
              source,
              execution.rootThread(),
              cut.targetHead(),
              target);
      recheck(input, request, cut);
      return ExecutionOperations.success(json, result);
    } catch (DomainException failure) {
      return ExecutionOperations.businessFailure(failure, input.args());
    }
  }

  private void recheck(
      ExecutionRequest input,
      WorkspaceOperationArgs.Compare request,
      ChatSpaceWorkspaces.ComparisonCut cut) {
    if (!cut.equals(workspaces.comparisonCut(input, request))) {
      throw DomainException.conflict("WORKSPACE_PLACEMENT_CHANGED", "Comparison scope changed");
    }
  }

  private static UUID key(String side, String scope) {
    return UUID.nameUUIDFromBytes((side + ":" + scope).getBytes(StandardCharsets.UTF_8));
  }
}
