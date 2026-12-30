package fun.fengwk.kkstudio.platform.harness.read;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.ToolArguments;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.tool.ReadWindowArguments;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionContext;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/** Platform reader for durable {@code resource://files/<uuid>} references. */
public final class PlatformResourceReadGateway implements ResourceReadGateway {

  private final PlatformResourceContentReader reader;

  public PlatformResourceReadGateway(PlatformResourceContentReader reader) {
    this.reader = Objects.requireNonNull(reader, "reader");
  }

  @Override
  public ToolResult read(ToolExecutionRequest request, Consumer<ToolResult> progress) {
    String callId = request.call().id();
    try {
      JsonNode arguments = ToolArguments.parse(request.call().argumentsJson());
      ReadWindowArguments window = ReadWindowArguments.parse(arguments);
      String uri = ToolArguments.text(arguments, "path");
      UUID fileToken = ResourceRef.fileToken(uri);
      if (fileToken == null) {
        throw new IllegalArgumentException("resource uri must carry a canonical file UUID");
      }
      ToolExecutionContext context = request.context();
      var result =
          reader.readResource(
              context.mediaCapabilities(),
              fileToken,
              window.offset(),
              window.limit(),
              window.columnOffset(),
              uri,
              ReadDeadline.after(request.timeout()));
      return switch (result) {
        case PlatformResourceContentReader.ResourceRead.Text text -> new ToolResult(
            callId, List.of(new TextResultContent(text.text())), false, "{}");
        case PlatformResourceContentReader.ResourceRead.Media media -> new ToolResult(
            callId, List.of(new ResourceResultContent(media.resource())), false, "{}");
      };
    } catch (PlatformReadException | IllegalArgumentException failure) {
      return ToolResult.error(callId, failure.getMessage());
    }
  }
}
