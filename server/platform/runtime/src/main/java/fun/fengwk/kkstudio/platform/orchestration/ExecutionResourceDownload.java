package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ResourceDownloadService.Download;
import fun.fengwk.kkstudio.platform.orchestration.ResourceDownloadService.Rejection;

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
  public ExecutionResult execute(ExecutionRequest input) {
    var args = input.args();
    var token = args.size() == 1 ? ResourceRef.fileToken(args.getFirst()) : null;
    if (token == null || !ResourceRef.sessionResourceUri(token).equals(args.getFirst())) {
      return ExecutionOperations.invalid();
    }
    return switch (service.download(input.execution(), token, input.authorized())) {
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
