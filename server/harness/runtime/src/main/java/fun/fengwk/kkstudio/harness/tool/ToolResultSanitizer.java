package fun.fengwk.kkstudio.harness.tool;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.text.NullCharacters;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** 将 {@link ToolResult} 的只读文本字段中的 NUL 替换为 U+FFFD；无 NUL 时原样返回同一实例。 */
public final class ToolResultSanitizer {

  private ToolResultSanitizer() {}

  public static ToolResult replaceNul(ToolResult result) {
    Objects.requireNonNull(result, "result");
    List<ResultContent> contents = new ArrayList<>(result.contents().size());
    boolean changed = false;
    for (ResultContent content : result.contents()) {
      ResultContent replacement = sanitizeContent(content);
      changed |= replacement != content;
      contents.add(replacement);
    }
    String detailsJson = sanitizeJson(result.detailsJson());
    if (!changed && detailsJson.equals(result.detailsJson())) {
      return result;
    }
    return new ToolResult(result.toolCallId(), contents, result.error(), detailsJson);
  }

  private static ResultContent sanitizeContent(ResultContent content) {
    if (content instanceof TextResultContent text) {
      String replaced = NullCharacters.replace(text.text());
      return replaced.equals(text.text()) ? text : new TextResultContent(replaced);
    }
    if (content instanceof JsonResultContent json) {
      String replaced = sanitizeJson(json.json());
      return replaced.equals(json.json()) ? json : new JsonResultContent(replaced);
    }
    if (content instanceof ResourceResultContent resource) {
      String preview =
          resource.preview() == null ? null : NullCharacters.replace(resource.preview());
      ResourceRef ref = sanitizeResourceRef(resource.resource());
      if (Objects.equals(preview, resource.preview()) && ref == resource.resource()) {
        return resource;
      }
      return new ResourceResultContent(ref, preview, resource.textMetadata());
    }
    return content;
  }

  private static ResourceRef sanitizeResourceRef(ResourceRef resource) {
    if (resource.name() == null) {
      return resource;
    }
    String name = NullCharacters.replace(resource.name());
    return name.equals(resource.name())
        ? resource
        : new ResourceRef(
            resource.uri(), resource.mediaType(), name, resource.size(), resource.sha256());
  }

  private static String sanitizeJson(String json) {
    JsonNode tree = JsonValues.readTree(json);
    JsonNode replaced = NullCharacters.replace(tree);
    return replaced == tree ? json : JsonValues.write(replaced);
  }
}
