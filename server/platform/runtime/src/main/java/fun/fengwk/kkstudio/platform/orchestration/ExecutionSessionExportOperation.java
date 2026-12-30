package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.util.Map;

@Component
final class ExecutionSessionExportOperation implements ExecutionOperations.Operation {
  private final SessionExportService service;
  private final ObjectMapper json;

  ExecutionSessionExportOperation(SessionExportService service, ObjectMapper json) {
    this.service = service;
    this.json = json;
  }

  @Override
  public String name() {
    return "session.export";
  }

  @Override
  public ExecutionResult execute(ExecutionRequest input) {
    var args = input.args();
    if (args.size() > 1) {
      return ExecutionOperations.invalid();
    }
    Long sessionId =
        args.isEmpty()
            ? input.execution().rootSession()
            : ExecutionOperations.parseId(args.getFirst());
    if (sessionId == null) {
      return ExecutionOperations.invalid();
    }
    var path = service.export(input.execution(), sessionId, input.authorized());
    return path == null
        ? ExecutionOperations.forbidden()
        : ExecutionOperations.success(json, Map.of("path", path));
  }
}
