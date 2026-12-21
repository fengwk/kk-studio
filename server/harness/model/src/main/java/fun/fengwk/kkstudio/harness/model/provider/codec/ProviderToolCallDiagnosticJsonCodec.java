package fun.fengwk.kkstudio.harness.model.provider.codec;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallDiagnostic;

import java.util.Objects;

/**
 * {@link ProviderToolCallDiagnostic} 的严格、确定性 JSON codec。
 *
 * <p>用于物化为 Assistant 历史中的 {@code JsonMessageContent} warning 节点。
 */
public final class ProviderToolCallDiagnosticJsonCodec {

  private static final String TYPE_TAG = "tool_call_diagnostic";

  private static final ObjectMapper OBJECT_MAPPER = HarnessJson.STRICT;

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  public String encode(ProviderToolCallDiagnostic diagnostic) {
    Objects.requireNonNull(diagnostic, "diagnostic");
    return write(encodeNode(diagnostic));
  }

  public ObjectNode encodeNode(ProviderToolCallDiagnostic diagnostic) {
    Objects.requireNonNull(diagnostic, "diagnostic");
    ObjectNode node = NODES.objectNode();
    node.put("type", TYPE_TAG);
    node.put("callIndex", diagnostic.callIndex());
    if (diagnostic.id() == null) {
      node.putNull("id");
    } else {
      node.put("id", diagnostic.id());
    }
    if (diagnostic.name() == null) {
      node.putNull("name");
    } else {
      node.put("name", diagnostic.name());
    }
    if (diagnostic.partialArguments() == null) {
      node.putNull("partialArguments");
    } else {
      node.put("partialArguments", diagnostic.partialArguments());
    }
    node.put("message", diagnostic.message());
    return node;
  }

  private static String write(JsonNode node) {
    try {
      return OBJECT_MAPPER.writeValueAsString(node);
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot encode tool call diagnostic JSON");
    }
  }
}
