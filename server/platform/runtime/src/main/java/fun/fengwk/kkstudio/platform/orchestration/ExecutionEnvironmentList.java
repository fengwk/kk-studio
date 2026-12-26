package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSummaryStatus;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Projects only usable, non-archived environments (never configuration or credentials). */
@Component
class ExecutionEnvironmentList implements ExecutionOperations.Operation {
  private final SpaceDirectoryInputs directory;
  private final SpaceRelations spaces;
  private final EnvironmentService environments;
  private final ObjectMapper json;

  ExecutionEnvironmentList(
      SpaceDirectoryInputs directory,
      SpaceRelations spaces,
      EnvironmentService environments,
      ObjectMapper json) {
    this.directory = directory;
    this.spaces = spaces;
    this.environments = environments;
    this.json = json;
  }

  private record EnvironmentListItem(UUID id, String name, UUID ownerId, boolean online) {}

  @Override
  public String name() {
    return "env.list";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    if (!args.isEmpty()) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    var visible =
        directory.environmentCandidates().stream()
            .filter(
                env ->
                    env.ownerId().equals(execution.actor())
                        || spaces.shared(
                            execution.space(), AssetKind.ENVIRONMENT, env.id(), env.ownerId()))
            .map(
                env -> {
                  EnvironmentSummaryStatus status =
                      environments.summaryStatus(EnvironmentId.of(env.id()));
                  return new EnvironmentListItem(
                      env.id(),
                      env.name(),
                      env.ownerId(),
                      status.status() == EnvironmentStatus.READY);
                })
            .toList();
    return ExecutionOperations.success(json, Map.of("environments", visible));
  }
}
