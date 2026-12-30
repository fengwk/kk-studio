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
final class ExecutionEnvironmentCopy implements ExecutionOperations.Operation {
  private final EnvironmentExecutionService service;
  private final ObjectMapper json;

  ExecutionEnvironmentCopy(EnvironmentExecutionService service, ObjectMapper json) {
    this.service = service;
    this.json = json;
  }

  @Override
  public String name() {
    return "env.cp";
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
                json, service.status(Kind.COPY, execution, source, reference));
      }
      case "publish-local" -> permitLocalPublish(execution, source, args);
      default -> ExecutionOperations.invalid();
    };
  }

  @Override
  public ExecutionResult receipt(
      EnvironmentId environment, Long source, Long turn, List<String> args) {
    var reference = ExecutionOperations.operationReference(args);
    return reference != null && service.notStarted(Kind.COPY, source, environment, turn, reference)
        ? ExecutionOperations.success(json, Map.of("confirmed", true))
        : ExecutionOperations.forbidden();
  }

  private ExecutionResult start(Execution execution, Long source, List<String> args) {
    if (args.size() != 6) {
      return ExecutionOperations.invalid();
    }
    UUID key = Uuids.parseCanonicalOrNull(args.get(1));
    Long from = ExecutionOperations.parseId(args.get(2));
    Long to = ExecutionOperations.parseId(args.get(3));
    if (key == null || from == null || to == null) {
      return ExecutionOperations.invalid();
    }
    return ExecutionOperations.environmentResult(
        json,
        service.start(
            execution,
            source,
            key,
            new Endpoint(from, args.get(4)),
            new Endpoint(to, args.get(5))));
  }

  private ExecutionResult permitLocalPublish(Execution execution, Long source, List<String> args) {
    Long id = ExecutionOperations.operationId(args);
    if (id == null) {
      return ExecutionOperations.invalid();
    }
    return service.permitLocalPublish(execution, source, id)
        ? ExecutionOperations.success(json, Map.of("authorized", true))
        : ExecutionOperations.forbidden();
  }
}
