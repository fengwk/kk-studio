package fun.fengwk.kkstudio.platform.harness.read;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.ToolArguments;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.contributor.api.ToolExecutionContext;
import fun.fengwk.kkstudio.harness.contributor.api.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;

import java.net.URI;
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
      String uri = ToolArguments.text(arguments, "path");
      UUID fileId = parseFileResource(uri);
      ToolExecutionContext context = request.context();
      if (context == null) {
        return ToolResult.error(callId, "resource URI requires a tool execution context");
      }
      var result =
          reader.readResource(
              context.rootSessionId(),
              context.mediaCapabilities(),
              fileId,
              positiveInt(arguments, "offset"),
              positiveInt(arguments, "limit"),
              positiveInt(arguments, "column_offset"),
              uri,
              ReadDeadline.after(request.timeout()));
      return switch (result) {
        case PlatformResourceContentReader.ResourceRead.Text text -> new ToolResult(
            callId, List.of(new TextResultContent(text.text())), false, "{}");
        case PlatformResourceContentReader.ResourceRead.Media media -> new ToolResult(
            callId,
            List.of(new ResourceResultContent(media.resource(), media.preview())),
            false,
            "{}");
      };
    } catch (PlatformReadException | IllegalArgumentException failure) {
      return ToolResult.error(callId, failure.getMessage());
    }
  }

  private static UUID parseFileResource(String value) {
    URI uri = URI.create(value);
    if (!"resource".equals(uri.getScheme())
        || !"files".equals(uri.getRawAuthority())
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null
        || uri.getRawPath() == null
        || !uri.getRawPath().startsWith("/")) {
      throw new IllegalArgumentException("resource uri must use the files namespace");
    }
    String fileId = uri.getRawPath().substring(1);
    try {
      return Uuids.parseCanonical(fileId, "resource file id");
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException("resource uri must carry a canonical file UUID", error);
    }
  }

  private static Integer positiveInt(JsonNode arguments, String field) {
    if (arguments == null) {
      return null;
    }
    JsonNode value = arguments.get(field);
    if (value == null || !value.isInt()) {
      return null;
    }
    int parsed = value.intValue();
    return parsed > 0 ? parsed : null;
  }
}
