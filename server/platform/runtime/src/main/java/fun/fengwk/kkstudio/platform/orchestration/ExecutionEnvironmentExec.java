package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey.Kind;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.EnvironmentExecutionService.Endpoint;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
final class ExecutionEnvironmentExec implements ExecutionOperations.Operation {
  private final EnvironmentExecutionService service;
  private final ObjectMapper json;

  ExecutionEnvironmentExec(EnvironmentExecutionService service, ObjectMapper json) {
    this.service = service;
    this.json = json;
  }

  @Override
  public String name() {
    return "env.exec";
  }

  @Override
  public ExecutionResult execute(ExecutionRequest input) {
    var execution = input.execution();
    var source = input.executionId();
    var args = input.args();
    if (args.isEmpty()) {
      return ExecutionOperations.invalid();
    }
    return switch (args.getFirst()) {
      case "start" -> start(execution, source, args);
      case "status" -> {
        var reference = ExecutionOperations.operationReference(args);
        yield reference == null
            ? ExecutionOperations.invalid()
            : ExecutionOperations.environmentResult(
                json, service.status(Kind.EXEC, execution, source, reference));
      }
      default -> ExecutionOperations.invalid();
    };
  }

  @Override
  public ExecutionResult receipt(
      EnvironmentId environment, Long source, Long turn, List<String> args) {
    var reference = ExecutionOperations.operationReference(args);
    return reference != null && service.notStarted(Kind.EXEC, source, environment, turn, reference)
        ? ExecutionOperations.success(json, Map.of("confirmed", true))
        : ExecutionOperations.forbidden();
  }

  private ExecutionResult start(Execution execution, Long source, List<String> args) {
    if (args.size() != 4) {
      return ExecutionOperations.invalid();
    }
    UUID key = Uuids.parseCanonicalOrNull(args.get(1));
    Long target = ExecutionOperations.parseId(args.get(2));
    if (key == null || target == null) {
      return ExecutionOperations.invalid();
    }
    return ExecutionOperations.environmentResult(
        json, service.start(execution, source, key, null, new Endpoint(target, args.get(3))));
  }
}
