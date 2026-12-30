package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ResourceDownloadService.Download;
import fun.fengwk.kkstudio.platform.orchestration.ResourceDownloadService.Rejection;

import java.util.List;
import java.util.function.BooleanSupplier;

@Component
final class ExecutionResourceDownload implements ExecutionOperations.Operation {
  private final ResourceDownloadService service;
  private final ObjectMapper json;

  ExecutionResourceDownload(ResourceDownloadService service, ObjectMapper json) {
    this.service = service;
    this.json = json;
  }

  @Override
  public String name() {
    return "resource.download";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return ExecutionOperations.forbidden();
  }

  @Override
  public ExecutionResult execute(
      Execution execution,
      List<String> args,
      String operationId,
      Long executionId,
      PluginTransfer transfer,
      BooleanSupplier authorized) {
    var token = args.size() == 1 ? ResourceRef.fileToken(args.getFirst()) : null;
    if (transfer != null
        || token == null
        || !ResourceRef.sessionResourceUri(token).equals(args.getFirst())) {
      return ExecutionOperations.invalid();
    }
    return switch (service.download(execution, token, authorized)) {
      case Rejection.DENIED -> ExecutionOperations.forbidden();
      case Rejection.UNAVAILABLE -> ExecutionOperations.unavailable();
        // The bounded byte count is a JSON number, not a string-encoded Long identity.
      case Download download -> ExecutionOperations.success(
          json,
          json.createObjectNode()
              .put("path", download.path())
              .put("mediaType", download.mediaType())
              .put("sizeBytes", download.sizeBytes()));
    };
  }
}
