package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.resource.ResourceUri;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextArtifactMetadata;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.result.ToolOutputLimit;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.spi.ToolResultSizeLimits;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * terminal {@link ToolResult} 的只读规划阶段：分类内容、聚合文本投影并核验最终 JSON 尺寸。
 *
 * <p>本阶段无任何副作用：所有确定性校验与尺寸测量都在首个资源写入之前完成，因此 {@link ToolResultFinalizer} 的执行阶段至多写入一个资源。
 */
final class TerminalResultPlan {

  private static final Pattern CANONICAL_MEDIA_TYPE =
      Pattern.compile("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+");

  static final String TEXT_ARTIFACT_LINKS = "textArtifactLinks";

  private TerminalResultPlan() {}

  /** 规划完整终态化结果：分类 → 文本投影 → canonical JSON 尺寸核验。 */
  static Plan plan(String toolName, ToolResult result, int maxOutputBytes) {
    List<TextPiece> textPieces = classifyContents(result.contents(), maxOutputBytes);
    Plan plan = assemble(result.contents(), textToStore(toolName, textPieces, maxOutputBytes));
    String details = result.detailsJson();
    if (plan.storedText() != null) {
      var links =
          ResourceUri.referencedFiles(
              new String(plan.storedText().bytes(), StandardCharsets.UTF_8));
      if (!links.isEmpty()) {
        var node = (ObjectNode) JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, details);
        if (node.has(TEXT_ARTIFACT_LINKS)) {
          throw new IllegalArgumentException("tool result details contain a reserved field");
        }
        var metadata = node.putArray(TEXT_ARTIFACT_LINKS);
        links.forEach(token -> metadata.add(ResourceRef.sessionResourceUri(token)));
        details = node.toString();
      }
    }
    requireTerminalSize(
        new ToolResult(result.toolCallId(), plan.contents(), result.error(), details));
    return new Plan(plan.contents(), plan.storedText(), details);
  }

  /** 逐项校验内容形状并收集文本片段；顺序与错误上下文都由原始 content 下标决定。 */
  private static List<TextPiece> classifyContents(List<ResultContent> source, int maxOutputBytes) {
    List<TextPiece> textPieces = new ArrayList<>();

    for (int index = 0; index < source.size(); index++) {
      switch (source.get(index)) {
        case TextResultContent text -> {
          TerminalTextMetrics.validateStrictUnicode(text.text(), "content at index " + index);
          textPieces.add(new TextPiece(index, text.text(), false));
        }
        case JsonResultContent json -> {
          TerminalTextMetrics.validateStrictUnicode(json.json(), "content at index " + index);
          textPieces.add(new TextPiece(index, json.json(), true));
        }
        case ResourceResultContent resource -> requireResourceShape(
            resource, index, maxOutputBytes);
      }
    }
    return textPieces;
  }

  /** 资源的字节已在对象存储：只校验形状并原样保留。Session 引用已按 Session 鉴权，不受输出上限约束。 */
  private static void requireResourceShape(
      ResourceResultContent resource, int index, int maxOutputBytes) {
    ResourceRef ref = resource.resource();
    requireCanonicalMediaType(ref.mediaType());
    if (ref.size() == null || ref.sha256() == null) {
      throw new IllegalArgumentException(
          "resource at index " + index + " must declare size and sha256");
    }
    if (ref.fileToken() == null) {
      if (ref.blobUploadId() == null) {
        throw new IllegalArgumentException(
            "resource at index " + index + " must be a staged upload or a session resource");
      }
      if (ref.size() > maxOutputBytes) {
        throw new OutputTooLargeException(
            ToolOutputLimit.exceededMessage(ref.size(), maxOutputBytes));
      }
    }
    if (resource.textMetadata() != null) {
      throw new IllegalArgumentException(
          "resource at index " + index + " must not declare text metadata");
    }
  }

  /**
   * 聚合全部 Text/Json 内容；超过内联阈值时返回需要外化的完整文本，否则返回 {@code null}。
   *
   * <p>顺序固定：先拼接，再按全文 UTF-8 字节做硬上限判定，然后才比较内联阈值——超出硬上限必须报 {@code OUTPUT_TOO_LARGE}，不能被外化路径吞掉。
   */
  private static StoredText textToStore(
      String toolName, List<TextPiece> textPieces, int maxOutputBytes) {
    if (textPieces.isEmpty()) {
      return null;
    }

    String joinedText = joinText(textPieces);
    // Measure without allocating an encoded copy so the error can report the exact byte count.
    long totalTextBytes = TerminalTextMetrics.utf8Length(joinedText);
    if (totalTextBytes > maxOutputBytes) {
      throw new OutputTooLargeException(
          ToolOutputLimit.exceededMessage(totalTextBytes, maxOutputBytes));
    }
    long totalTextLines = TerminalTextMetrics.countPhysicalLines(joinedText);
    if (totalTextBytes <= ToolResultFinalizer.inlineMaxUtf8Bytes(toolName)
        && totalTextLines <= ToolResultFinalizer.inlineMaxLines(toolName)) {
      return null;
    }
    boolean singleJson = textPieces.size() == 1 && textPieces.getFirst().isJson();
    String mediaType = singleJson ? "application/json" : "text/plain";
    String name = toolName + "-result." + (singleJson ? "json" : "txt");
    String sha = TerminalTextMetrics.sha256Utf8(joinedText, "tool output");
    return new StoredText(
        textPieces.getFirst().index(),
        plannedReference(mediaType, name, totalTextBytes, sha),
        TerminalTextMetrics.extractRawPreview(joinedText),
        new TextArtifactMetadata(totalTextBytes, totalTextLines),
        joinedText.getBytes(StandardCharsets.UTF_8));
  }

  private static String joinText(List<TextPiece> textPieces) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < textPieces.size(); i++) {
      if (i > 0) {
        sb.append("\n\n");
      }
      sb.append(textPieces.get(i).text());
    }
    return sb.toString();
  }

  /** 外化时在首个文本位置放入资源引用并移除其余文本，非文本内容保持原有顺序。 */
  private static Plan assemble(List<ResultContent> source, StoredText stored) {
    if (stored == null) {
      return new Plan(source, null, null);
    }
    List<ResultContent> contents = new ArrayList<>();
    for (int index = 0; index < source.size(); index++) {
      if (index == stored.index()) {
        contents.add(
            new ResourceResultContent(stored.planned(), stored.preview(), stored.metadata()));
      } else if (source.get(index) instanceof ResourceResultContent resource) {
        contents.add(resource);
      }
    }
    return new Plan(contents, stored, null);
  }

  /** 投影结果的 canonical JSON 必须在 1 MiB 内；超限是确定性拒绝，必须在任何写入之前抛出。 */
  private static void requireTerminalSize(ToolResult projectedResult) {
    if (ToolResultJsonCodec.exceedsEncodedUtf8Bytes(
        projectedResult, ToolResultSizeLimits.MAX_TERMINAL_RESULT_UTF8_BYTES)) {
      throw new IllegalArgumentException(
          "result must not exceed "
              + ToolResultSizeLimits.MAX_TERMINAL_RESULT_UTF8_BYTES
              + " bytes of canonical tool result JSON");
    }
  }

  private static void requireCanonicalMediaType(String mediaType) {
    if (mediaType == null || !CANONICAL_MEDIA_TYPE.matcher(mediaType).matches()) {
      throw new IllegalArgumentException(
          "mediaType must be canonical lowercase type/subtype without parameters");
    }
  }

  private static ResourceRef plannedReference(
      String mediaType, String name, Long size, String sha256) {
    return new ResourceRef(
        ResourceRef.sessionResourceUri(new UUID(0L, 0L)), mediaType, name, size, sha256);
  }

  /** 已完成的只读计划；{@code storedText} 非空时，{@code contents} 中对应位置是待写入资源的占位引用。 */
  record Plan(List<ResultContent> contents, StoredText storedText, String detailsJson) {}

  /** 需要写成一个 managed Resource 的完整文本投影；{@code index} 之前没有文本，因此在原始与投影内容中位置相同。 */
  record StoredText(
      int index,
      ResourceRef planned,
      String preview,
      TextArtifactMetadata metadata,
      byte[] bytes) {}

  private record TextPiece(int index, String text, boolean isJson) {}

  /** 全文超出输出硬上限：plan 阶段据此投影为 {@code OUTPUT_TOO_LARGE}，绝不触达资源存储。 */
  static final class OutputTooLargeException extends RuntimeException {
    OutputTooLargeException(String message) {
      super(message);
    }
  }
}
