package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;

import java.util.List;
import java.util.Map;

/** Projects only usable, non-archived environments (never configuration or credentials). */
@Component
class ExecutionEnvironmentList implements ExecutionOperations.Operation {
  private final ChatSpaceDirectoryInputs directory;
  private final ChatSpaceRelations spaces;
  private final ObjectMapper json;

  ExecutionEnvironmentList(
      ChatSpaceDirectoryInputs directory, ChatSpaceRelations spaces, ObjectMapper json) {
    this.directory = directory;
    this.spaces = spaces;
    this.json = json;
  }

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
            .toList();
    return ExecutionOperations.success(json, Map.of("environments", visible));
  }
}
