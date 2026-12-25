package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.BinaryResultContent;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextArtifactMetadata;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.FileTool;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

/**
 * {@link ToolResultFinalizer} 单元测试：
 *
 * <ul>
 *   <li>50 KiB / 2000 物理行内联判定；
 *   <li>可信内置 {@code read} 身份的 320 KiB / 2020 物理行加宽内联判定（其他工具与 MCP 同名变体保持默认预算）；
 *   <li>大输出聚合投影（唯一 ResourceResultContent、首文本位置替换、非文本顺序保留）；
 *   <li>严格 UTF-8 与物理行计数、UTF-8/行数安全的 raw preview（无 marker）；
 *   <li>16 MiB 硬上限（OUTPUT_TOO_LARGE）；
 *   <li>无效 Unicode（INVALID_RESULT）；
 *   <li>存储失败收敛（RESOURCE_STORE_FAILED）。
 * </ul>
 */
class ToolResultFinalizerTest {

  private static final String TOOL_NAME = "demo_tool";
  private static final int DEFAULT_RESOURCE_MAX_BYTES = 16 * 1024 * 1024;

  @Test
  void countPhysicalLinesMatchesSpec() {
    assertEquals(0, ToolResultFinalizer.countPhysicalLines(null));
    assertEquals(0, ToolResultFinalizer.countPhysicalLines(""));
    assertEquals(1, ToolResultFinalizer.countPhysicalLines("hello"));
    assertEquals(1, ToolResultFinalizer.countPhysicalLines("hello\n"));
    assertEquals(1, ToolResultFinalizer.countPhysicalLines("hello\r\n"));
    assertEquals(2, ToolResultFinalizer.countPhysicalLines("hello\nworld"));
    assertEquals(2, ToolResultFinalizer.countPhysicalLines("hello\r\nworld\r\n"));
    assertEquals(1, ToolResultFinalizer.countPhysicalLines("\n"));
    assertEquals(2, ToolResultFinalizer.countPhysicalLines("\n\n"));
    assertEquals(3, ToolResultFinalizer.countPhysicalLines("a\nb\nc"));
  }

  @Test
  void extractRawPreviewIsUtf8AndLineSafeWithoutMarker() {
    assertEquals("", ToolResultFinalizer.extractRawPreview(null));
    assertEquals("", ToolResultFinalizer.extractRawPreview(""));

    // 小文本原样返回
    String small = "hello world\nline 2";
    assertEquals(small, ToolResultFinalizer.extractRawPreview(small));

    // 超过 20 行：截断在第 20 行，不开启第 21 行
    StringBuilder thirtyLines = new StringBuilder();
    for (int i = 1; i <= 30; i++) {
      thirtyLines.append("line ").append(i).append("\n");
    }
    String previewLines = ToolResultFinalizer.extractRawPreview(thirtyLines.toString());
    assertEquals(20, ToolResultFinalizer.countPhysicalLines(previewLines));
    assertTrue(previewLines.endsWith("line 20\n"));
    assertFalse(previewLines.contains("line 21"));

    // 超过 2048 字节：截断在 2048 字节内且不截断 code point
    String longLine = "a".repeat(3000);
    String previewBytes = ToolResultFinalizer.extractRawPreview(longLine);
    assertEquals(ToolResultFinalizer.TRUNCATED_PREVIEW_MAX_UTF8_BYTES, previewBytes.length());
    assertFalse(previewBytes.contains("..."));

    // 包含 4-byte emoji 且边界在 emoji 中间时，不会产生破碎码点
    int budget = ToolResultFinalizer.TRUNCATED_PREVIEW_MAX_UTF8_BYTES;
    String emojiText = "a".repeat(budget - 1) + "\uD83D\uDE00" + "tail".repeat(100);
    String previewEmoji = ToolResultFinalizer.extractRawPreview(emojiText);
    assertEquals("a".repeat(budget - 1), previewEmoji);
    byte[] emojiBytes = previewEmoji.getBytes(StandardCharsets.UTF_8);
    assertTrue(emojiBytes.length <= budget);
  }

  @Test
  void inlinesWhenBothBytesAndLinesAreWithinThreshold() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);

    ToolResult result =
        new ToolResult(
            "call-1",
            List.of(
                new TextResultContent("first line\n"),
                new JsonResultContent("{\"status\":\"ok\"}")),
            false,
            "{}");

    ToolResultFinalizer.Outcome outcome = finalizer.finalizeResult(TOOL_NAME, result);
    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(ToolResultFinalizer.Outcome.Success.class, outcome);

    assertEquals(0, store.puts.size());
    assertEquals(2, success.result().contents().size());
    assertEquals("first line\n", ((TextResultContent) success.result().contents().get(0)).text());
    assertEquals(
        "{\"status\":\"ok\"}", ((JsonResultContent) success.result().contents().get(1)).json());
  }


  @Test
  void keepsFieldsBeforeNulInDetailsJson() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);
    ToolResult result =
        new ToolResult(
            "call-1",
            List.of(new TextResultContent("ok")),
            false,
            "{\"first\":\"keep\",\"second\":\"a\\u0000b\",\"third\":\"tail\"}");

    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class, finalizer.finalizeResult(TOOL_NAME, result));
    assertEquals(
        "{\"first\":\"keep\",\"second\":\"a�b\",\"third\":\"tail\"}",
        success.result().detailsJson());
  }

  @Test
  void replacesNulInResultTextsJsonResourcesAndDetails() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);
    ResourceRef resource =
        new ResourceRef(
            ResourceRef.sessionResourceUri(UUID.randomUUID()),
            "text/plain",
            "a.txt",
            3L,
            "a".repeat(64));
    ToolResult result =
        new ToolResult(
            "call-1",
            List.of(
                new TextResultContent("a\u0000b"),
                new JsonResultContent("{\"text\":\"a\\u0000b\"}"),
                new ResourceResultContent(resource, "p\u0000v")),
            false,
            "{\"detail\":\"d\\u0000e\"}");

    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class, finalizer.finalizeResult(TOOL_NAME, result));
    ToolResult sanitized = success.result();
    assertEquals("a\uFFFDb", ((TextResultContent) sanitized.contents().get(0)).text());
    assertEquals(
        "{\"text\":\"a\uFFFDb\"}",
        ((JsonResultContent) sanitized.contents().get(1)).json());
    assertEquals(
        "p\uFFFDv", ((ResourceResultContent) sanitized.contents().get(2)).preview());
    assertEquals("{\"detail\":\"d\uFFFDe\"}", sanitized.detailsJson());
  }

  @Test
  void cleanJsonAndDetailsKeepOriginalTextExactly() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);
    String json = "{ \"amount\": 1e-7, \"ok\": true }";
    String details = "{\"z\":1,\"a\":2}";
    ToolResult result =
        new ToolResult(
            "call-1", List.of(new JsonResultContent(json)), false, details);

    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class, finalizer.finalizeResult(TOOL_NAME, result));
    assertEquals(json, ((JsonResultContent) success.result().contents().getFirst()).json());
    assertEquals(details, success.result().detailsJson());
  }

  @Test
  void externalizesSanitizedTextBytesAndPreview() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);
    String large = "a".repeat(ToolResultFinalizer.INLINE_MAX_UTF8_BYTES) + "\u0000tail";
    ToolResult result =
        new ToolResult("call-1", List.of(new TextResultContent(large)), false, "{}");

    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class, finalizer.finalizeResult(TOOL_NAME, result));
    assertEquals(1, store.puts.size());
    String stored = new String(store.puts.getFirst().content(), StandardCharsets.UTF_8);
    assertEquals("a".repeat(ToolResultFinalizer.INLINE_MAX_UTF8_BYTES) + "\uFFFDtail", stored);
    ResourceResultContent content =
        assertInstanceOf(ResourceResultContent.class, success.result().contents().getFirst());
    assertFalse(content.preview().contains("\u0000"));
    assertEquals(ToolResultFinalizer.TRUNCATED_PREVIEW_MAX_UTF8_BYTES, content.preview().length());
  }

  @Test
  void externalizesWhenUtf8BytesExceedThreshold() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);

    String largeText = "x".repeat(ToolResultFinalizer.INLINE_MAX_UTF8_BYTES + 1);
    ToolResult result =
        new ToolResult("call-1", List.of(new TextResultContent(largeText)), false, "{}");

    ToolResultFinalizer.Outcome outcome = finalizer.finalizeResult(TOOL_NAME, result);
    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(ToolResultFinalizer.Outcome.Success.class, outcome);

    assertEquals(1, store.puts.size());
    assertEquals("text/plain", store.puts.get(0).mediaType());
    assertEquals("demo_tool-result.txt", store.puts.get(0).name());

    assertEquals(1, success.result().contents().size());
    ResourceResultContent resource =
        assertInstanceOf(ResourceResultContent.class, success.result().contents().get(0));
    assertEquals("demo_tool-result.txt", resource.resource().name());
    assertNotNull(resource.textMetadata());
    assertEquals(largeText.length(), resource.textMetadata().totalBytes());
    assertEquals(1, resource.textMetadata().totalLines());
    assertEquals(ToolResultFinalizer.extractRawPreview(largeText), resource.preview());
  }

  @Test
  void externalizesWhenPhysicalLinesExceedThreshold() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);

    // 2001 行，每行 "a\n"，总字节 4002（远小于 50 KiB），但行数超出 2000 行
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 2001; i++) {
      sb.append("a\n");
    }
    String multiLine = sb.toString();

    ToolResult result =
        new ToolResult("call-1", List.of(new TextResultContent(multiLine)), false, "{}");

    ToolResultFinalizer.Outcome outcome = finalizer.finalizeResult(TOOL_NAME, result);
    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(ToolResultFinalizer.Outcome.Success.class, outcome);

    assertEquals(1, store.puts.size());
    ResourceResultContent resource =
        assertInstanceOf(ResourceResultContent.class, success.result().contents().get(0));
    assertNotNull(resource.textMetadata());
    assertEquals(2001, resource.textMetadata().totalLines());
  }

  @Test
  void singleJsonExternalizedGetsJsonMediaTypeAndExtension() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);

    String largeJson =
        "{\"field\":\"" + "y".repeat(ToolResultFinalizer.INLINE_MAX_UTF8_BYTES) + "\"}";
    ToolResult result =
        new ToolResult("call-1", List.of(new JsonResultContent(largeJson)), false, "{}");

    ToolResultFinalizer.Outcome outcome = finalizer.finalizeResult(TOOL_NAME, result);
    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(ToolResultFinalizer.Outcome.Success.class, outcome);

    assertEquals(1, store.puts.size());
    assertEquals("application/json", store.puts.get(0).mediaType());
    assertEquals("demo_tool-result.json", store.puts.get(0).name());
    ResourceResultContent res =
        assertInstanceOf(ResourceResultContent.class, success.result().contents().get(0));
    assertEquals("demo_tool-result.json", res.resource().name());
  }

  @Test
  void multipleContentsPreservesNonTextAndReplacesAtFirstTextIndex() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);

    byte[] bin1 = new byte[] {1, 2};
    byte[] bin2 = new byte[] {3, 4};
    String largeText1 = "a".repeat(30000);
    String largeText2 = "b".repeat(30000); // 30000 + 2 + 30000 = 60002 > 50 KiB

    ToolResult result =
        new ToolResult(
            "call-1",
            List.of(
                new BinaryResultContent("image/png", bin1),
                new TextResultContent(largeText1),
                new BinaryResultContent("image/jpeg", bin2),
                new TextResultContent(largeText2)),
            false,
            "{}");

    ToolResultFinalizer.Outcome outcome = finalizer.finalizeResult(TOOL_NAME, result);
    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(ToolResultFinalizer.Outcome.Success.class, outcome);

    // bin1, text, bin2 均入 store（3 次 put）
    assertEquals(3, store.puts.size());
    // 结果 contents: [bin1 resource, text artifact resource, bin2 resource]
    assertEquals(3, success.result().contents().size());

    ResourceResultContent res1 =
        assertInstanceOf(ResourceResultContent.class, success.result().contents().get(0));
    assertEquals("demo_tool-result-1", res1.resource().name());
    assertNull(res1.textMetadata());

    ResourceResultContent textRes =
        assertInstanceOf(ResourceResultContent.class, success.result().contents().get(1));
    assertEquals("demo_tool-result.txt", textRes.resource().name());
    assertNotNull(textRes.textMetadata());

    ResourceResultContent res2 =
        assertInstanceOf(ResourceResultContent.class, success.result().contents().get(2));
    assertEquals("demo_tool-result-3", res2.resource().name());
    assertNull(res2.textMetadata());
  }

  @Test
  void hardLimitExceededReturnsOutputTooLarge() {
    RecordingStager store = new RecordingStager();
    int limit = 100;
    ToolResultFinalizer finalizer = finalizer(store, () -> limit);

    ToolResult result =
        new ToolResult(
            "call-1", List.of(new TextResultContent("x".repeat(limit + 1))), false, "{}");

    ToolResultFinalizer.Outcome outcome = finalizer.finalizeResult(TOOL_NAME, result);
    ToolResultFinalizer.Outcome.Failed failed =
        assertInstanceOf(ToolResultFinalizer.Outcome.Failed.class, outcome);

    assertEquals(ToolResultFinalizer.OUTPUT_TOO_LARGE_KIND, failed.error().kind());
    assertEquals(0, store.puts.size()); // all-or-nothing: 绝不 put
  }

  @Test
  void readsOutputLimitAgainForTheNextCall() {
    RecordingStager store = new RecordingStager();
    AtomicInteger limit = new AtomicInteger(100);
    ToolResultFinalizer finalizer = finalizer(store, limit::get);
    ToolResult result =
        new ToolResult("call-1", List.of(new TextResultContent("x".repeat(200))), false, "{}");

    assertInstanceOf(
        ToolResultFinalizer.Outcome.Failed.class, finalizer.finalizeResult(TOOL_NAME, result));
    limit.set(10_000);
    assertInstanceOf(
        ToolResultFinalizer.Outcome.Success.class, finalizer.finalizeResult(TOOL_NAME, result));
  }

  @Test
  void invalidUnicodeReturnsInvalidResult() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);

    // 孤立未配对高代理项
    String badUnicode = "bad: \uD800 tail";
    ToolResult result =
        new ToolResult("call-1", List.of(new TextResultContent(badUnicode)), false, "{}");

    ToolResultFinalizer.Outcome outcome = finalizer.finalizeResult(TOOL_NAME, result);
    ToolResultFinalizer.Outcome.Failed failed =
        assertInstanceOf(ToolResultFinalizer.Outcome.Failed.class, outcome);

    assertEquals(ToolResultFinalizer.INVALID_RESULT_KIND, failed.error().kind());
    assertEquals(0, store.puts.size());
  }

  @Test
  void storeFailureReturnsResourceStoreFailed() {
    ToolResultFinalizer finalizer =
        new ToolResultFinalizer(
            stager(
                (mediaType, name, content) -> {
                  throw new IllegalStateException("disk full");
                }),
            () -> DEFAULT_RESOURCE_MAX_BYTES);

    String largeText = "x".repeat(ToolResultFinalizer.INLINE_MAX_UTF8_BYTES + 1);
    ToolResult result =
        new ToolResult("call-1", List.of(new TextResultContent(largeText)), false, "{}");

    ToolResultFinalizer.Outcome outcome = finalizer.finalizeResult(TOOL_NAME, result);
    ToolResultFinalizer.Outcome.StoreFailed storeFailed =
        assertInstanceOf(ToolResultFinalizer.Outcome.StoreFailed.class, outcome);

    assertEquals(ToolResultFinalizer.RESOURCE_STORE_FAILED_KIND, storeFailed.error().kind());
    assertFalse(storeFailed.error().message().contains("disk full"));
  }

  @Test
  void binaryOversizedOrInvalidMediaTypeIsRejected() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store, () -> 100);

    // 超过 100 字节的 binary
    ToolResult oversized =
        new ToolResult(
            "call-1", List.of(new BinaryResultContent("image/png", new byte[101])), false, "{}");
    ToolResultFinalizer.Outcome tooLarge = finalizer.finalizeResult(TOOL_NAME, oversized);
    assertEquals(
        ToolResultFinalizer.OUTPUT_TOO_LARGE_KIND,
        assertInstanceOf(ToolResultFinalizer.Outcome.Failed.class, tooLarge).error().kind());

    // 非法 mediaType
    ToolResult invalidType =
        new ToolResult(
            "call-2",
            List.of(new BinaryResultContent("IMAGE/PNG;charset=utf-8", new byte[10])),
            false,
            "{}");
    ToolResultFinalizer.Outcome invalid = finalizer.finalizeResult(TOOL_NAME, invalidType);
    assertEquals(
        ToolResultFinalizer.INVALID_RESULT_KIND,
        assertInstanceOf(ToolResultFinalizer.Outcome.Failed.class, invalid).error().kind());
  }

  @Test
  void daemonTextBinaryIsPersistedWithRecomputedMetadataAndPreview() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);
    String text = "hello\nworld\n";
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    BinaryResultContent binary =
        new BinaryResultContent("text/plain", bytes, new TextArtifactMetadata(bytes.length, 2));

    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class,
            finalizer.finalizeResult(
                TOOL_NAME, new ToolResult("call-1", List.of(binary), false, "{}")));
    ResourceResultContent resource =
        assertInstanceOf(ResourceResultContent.class, success.result().contents().get(0));

    assertEquals(text, resource.preview());
    assertEquals(new TextArtifactMetadata(bytes.length, 2), resource.textMetadata());
    assertEquals(1, store.puts.size());
  }

  @Test
  void daemonTextBinaryRejectsInvalidUtf8OrLineMetadataBeforeStorage() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);
    BinaryResultContent invalidUtf8 =
        new BinaryResultContent(
            "text/plain", new byte[] {(byte) 0xC3, (byte) 0x28}, new TextArtifactMetadata(2, 1));
    BinaryResultContent wrongLines =
        new BinaryResultContent(
            "text/plain", "a\nb".getBytes(StandardCharsets.UTF_8), new TextArtifactMetadata(3, 1));

    assertEquals(
        ToolResultFinalizer.INVALID_RESULT_KIND,
        assertInstanceOf(
                ToolResultFinalizer.Outcome.Failed.class,
                finalizer.finalizeResult(
                    TOOL_NAME, new ToolResult("call-1", List.of(invalidUtf8), false, "{}")))
            .error()
            .kind());
    assertEquals(
        ToolResultFinalizer.INVALID_RESULT_KIND,
        assertInstanceOf(
                ToolResultFinalizer.Outcome.Failed.class,
                finalizer.finalizeResult(
                    TOOL_NAME, new ToolResult("call-2", List.of(wrongLines), false, "{}")))
            .error()
            .kind());
    assertTrue(store.puts.isEmpty());
  }

  @Test
  void rejectsUnmanagedResourceWithoutEchoingItsUri() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store);
    String secretUri = "https://example.com/private-token";
    ResourceRef external = new ResourceRef(secretUri, "image/png", "image.png", 1L, "a".repeat(64));

    ToolResultFinalizer.Outcome.Failed failed =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Failed.class,
            finalizer.finalizeResult(
                TOOL_NAME,
                new ToolResult(
                    "call-1", List.of(new ResourceResultContent(external)), false, "{}")));

    assertEquals(ToolResultFinalizer.INVALID_RESULT_KIND, failed.error().kind());
    assertFalse(failed.error().message().contains(secretUri));
    assertTrue(store.puts.isEmpty());
  }

  /** Daemon 已直传的 media 引用只做形状/体积校验并原样透传，不得再次 staging。 */
  @Test
  void daemonUploadReferencePassesThroughWithoutStaging() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store, () -> 100);
    byte[] bytes = new byte[] {1, 2, 3};
    ResourceRef upload =
        new ResourceRef(
            ResourceRef.blobUploadUri(UUID.randomUUID()),
            "image/png",
            "untrusted.png",
            (long) bytes.length,
            sha256Hex(bytes));
    ResourceResultContent source = new ResourceResultContent(upload, "preview");

    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class,
            finalizer.finalizeResult(
                TOOL_NAME, new ToolResult("call-1", List.of(source), false, "{}")));

    assertEquals(source, success.result().contents().getFirst());
    assertTrue(store.puts.isEmpty());
  }

  /** Daemon 直传仅用于 media；文本工件元数据与超出业务上限的声明必须在任何 Store I/O 前拒绝。 */
  @Test
  void daemonUploadReferenceRejectsTextMetadataAndOversize() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store, () -> 100);
    byte[] bytes = new byte[] {1, 2, 3};
    ResourceRef upload =
        new ResourceRef(
            ResourceRef.blobUploadUri(UUID.randomUUID()),
            "application/octet-stream",
            null,
            (long) bytes.length,
            sha256Hex(bytes));

    ToolResultFinalizer.Outcome textArtifact =
        finalizer.finalizeResult(
            TOOL_NAME,
            new ToolResult(
                "call-1",
                List.of(
                    new ResourceResultContent(
                        upload, null, new TextArtifactMetadata(bytes.length, 1))),
                false,
                "{}"));
    ToolResultFinalizer.Outcome oversized =
        finalizer(store, () -> 2)
            .finalizeResult(
                TOOL_NAME,
                new ToolResult("call-2", List.of(new ResourceResultContent(upload)), false, "{}"));

    assertEquals(
        ToolResultFinalizer.INVALID_RESULT_KIND,
        assertInstanceOf(ToolResultFinalizer.Outcome.Failed.class, textArtifact).error().kind());
    assertEquals(
        ToolResultFinalizer.OUTPUT_TOO_LARGE_KIND,
        assertInstanceOf(ToolResultFinalizer.Outcome.Failed.class, oversized).error().kind());
    assertTrue(store.puts.isEmpty());
  }

  /**
   * 平台已授权的 Session Blob durable 引用只做形状校验并原样透传：不重新 staging，也不受暂存体积上限约束 （字节已在全局对象存储且已按 Session 引用鉴权）。
   */
  @Test
  void sessionResourceReferencePassesThroughWithoutStoreIoOrSizeLimit() {
    RecordingStager store = new RecordingStager();
    // 暂存上限刻意小于声明体积，证明该路径不受其约束。
    ToolResultFinalizer finalizer = finalizer(store, () -> 2);
    ResourceRef session =
        new ResourceRef(
            ResourceRef.sessionResourceUri(UUID.randomUUID()),
            "image/png",
            "blob",
            9L,
            "a".repeat(64));
    ResourceResultContent source = new ResourceResultContent(session, "preview");

    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class,
            finalizer.finalizeResult(
                TOOL_NAME, new ToolResult("call-1", List.of(source), false, "{}")));

    assertEquals(source, success.result().contents().getFirst());
    assertTrue(store.puts.isEmpty());
  }

  /** 已授权 Session Blob 只用于 media：声明文本工件元数据必须在任何 Store I/O 前拒绝。 */
  @Test
  void sessionResourceReferenceRejectsTextMetadata() {
    RecordingStager store = new RecordingStager();
    ToolResultFinalizer finalizer = finalizer(store, () -> 100);
    ResourceRef session =
        new ResourceRef(
            ResourceRef.sessionResourceUri(UUID.randomUUID()),
            "image/png",
            "blob",
            3L,
            "a".repeat(64));

    ToolResultFinalizer.Outcome outcome =
        finalizer.finalizeResult(
            TOOL_NAME,
            new ToolResult(
                "call-1",
                List.of(new ResourceResultContent(session, null, new TextArtifactMetadata(3, 1))),
                false,
                "{}"));

    assertEquals(
        ToolResultFinalizer.INVALID_RESULT_KIND,
        assertInstanceOf(ToolResultFinalizer.Outcome.Failed.class, outcome).error().kind());
    assertTrue(store.puts.isEmpty());
  }

  /** 终态化器按模型可见 name 识别可信内置 read；该 name 与内置 read 工具常量一致，是加宽预算的唯一入口。 */
  @Test
  void builtinReadIdentityIsTheTrustedNameTheFinalizerWidens() {
    // 工具身份就是模型可见 name：CompositeRuntimeToolCatalog 对跨源/同源同名 fail-closed，
    // 因此 "read" 只能解析到内置 read 工具，任意 MCP 同名工具无法借此放宽预算。
    assertEquals("read", FileTool.READ_NAME);
  }

  /** read 契约上限（2000 行、51200 UTF-8 字节 正文）加行号/header 后仍完整内联，不被 50 KiB 二次外化。 */
  @Test
  void inlinesBuiltinReadMaxWindowWithEmojiBodyAndLineNumbers() {
    RecordingStager store = new RecordingStager();
    String payload = readWindow(numberedWindow(2000, "x", 25));
    // 正文 50000 个 ASCII 字节，加 2000 行行号与 header 仍在 320 KiB 内
    assertTrue(
        payload.getBytes(StandardCharsets.UTF_8).length
            > ToolResultFinalizer.INLINE_MAX_UTF8_BYTES);
    assertTrue(
        payload.getBytes(StandardCharsets.UTF_8).length
            < ToolResultFinalizer.READ_INLINE_MAX_UTF8_BYTES);
    assertTrue(
        ToolResultFinalizer.countPhysicalLines(payload)
            <= ToolResultFinalizer.READ_INLINE_MAX_LINES);

    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class,
            finalizer(store)
                .finalizeResult(
                    FileTool.READ_NAME,
                    new ToolResult(
                        "call-1", List.of(new TextResultContent(payload)), false, "{}")));

    assertTrue(store.puts.isEmpty());
    assertEquals(1, success.result().contents().size());
    assertEquals(payload, ((TextResultContent) success.result().contents().getFirst()).text());
  }

  /** ASCII 与 CJK 正文同样按 read 加宽预算内联：60 KiB ASCII 文本不触发 20 行 / 2 KiB 预览外化。 */
  @Test
  void inlinesBuiltinReadAsciiAndCjkWindows() {
    String ascii = readWindow(numberedWindow(2000, "a", 30));
    String cjk = readWindow(numberedWindow(2000, "\u4E2D", 30));
    assertTrue(
        ascii.getBytes(StandardCharsets.UTF_8).length > ToolResultFinalizer.INLINE_MAX_UTF8_BYTES);
    assertTrue(
        cjk.getBytes(StandardCharsets.UTF_8).length > ToolResultFinalizer.INLINE_MAX_UTF8_BYTES);

    for (String payload : List.of(ascii, cjk)) {
      RecordingStager store = new RecordingStager();
      ToolResultFinalizer.Outcome.Success success =
          assertInstanceOf(
              ToolResultFinalizer.Outcome.Success.class,
              finalizer(store)
                  .finalizeResult(
                      FileTool.READ_NAME,
                      new ToolResult(
                          "call-1", List.of(new TextResultContent(payload)), false, "{}")));
      assertTrue(store.puts.isEmpty());
      assertEquals(payload, ((TextResultContent) success.result().contents().getFirst()).text());
    }
  }

  /** 超出 read 加宽预算（字节或物理行）仍按硬约束资源化，且 preview 保持有界。 */
  @Test
  void externalizesBuiltinReadWindowBeyondInlineBudget() {
    // 字节超限：320 KiB + 1
    RecordingStager byteStore = new RecordingStager();
    String oversized = "x".repeat(ToolResultFinalizer.READ_INLINE_MAX_UTF8_BYTES + 1);
    ToolResultFinalizer.Outcome.Success byteSuccess =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class,
            finalizer(byteStore)
                .finalizeResult(
                    FileTool.READ_NAME,
                    new ToolResult(
                        "call-1", List.of(new TextResultContent(oversized)), false, "{}")));
    assertEquals(1, byteStore.puts.size());
    ResourceResultContent byteResource =
        assertInstanceOf(ResourceResultContent.class, byteSuccess.result().contents().getFirst());
    assertEquals("read-result.txt", byteResource.resource().name());
    assertEquals(ToolResultFinalizer.extractRawPreview(oversized), byteResource.preview());

    // 物理行超限：2021 行（字节远小于 320 KiB）
    RecordingStager lineStore = new RecordingStager();
    String manyLines = "a\n".repeat(ToolResultFinalizer.READ_INLINE_MAX_LINES + 1);
    ToolResultFinalizer.Outcome.Success lineSuccess =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class,
            finalizer(lineStore)
                .finalizeResult(
                    FileTool.READ_NAME,
                    new ToolResult(
                        "call-2", List.of(new TextResultContent(manyLines)), false, "{}")));
    assertEquals(1, lineStore.puts.size());
    ResourceResultContent lineResource =
        assertInstanceOf(ResourceResultContent.class, lineSuccess.result().contents().getFirst());
    assertNotNull(lineResource.textMetadata());
    assertEquals(
        ToolResultFinalizer.READ_INLINE_MAX_LINES + 1, lineResource.textMetadata().totalLines());
  }

  /** 加宽预算只属于可信内置 read：普通工具与 MCP 风格的名称变体保持 50 KiB / 2000 行默认预算。 */
  @Test
  void widenedInlineBudgetAppliesOnlyToTrustedBuiltinReadIdentity() {
    String overDefault = "y".repeat(ToolResultFinalizer.INLINE_MAX_UTF8_BYTES + 1);

    RecordingStager readStore = new RecordingStager();
    assertInstanceOf(
        ToolResultFinalizer.Outcome.Success.class,
        finalizer(readStore)
            .finalizeResult(
                FileTool.READ_NAME,
                new ToolResult(
                    "call-1", List.of(new TextResultContent(overDefault)), false, "{}")));
    assertTrue(readStore.puts.isEmpty());

    for (String otherTool : List.of("demo_tool", "read_file", "Read")) {
      RecordingStager store = new RecordingStager();
      ToolResultFinalizer.Outcome.Success success =
          assertInstanceOf(
              ToolResultFinalizer.Outcome.Success.class,
              finalizer(store)
                  .finalizeResult(
                      otherTool,
                      new ToolResult(
                          "call-2", List.of(new TextResultContent(overDefault)), false, "{}")));
      assertEquals(1, store.puts.size(), otherTool + " must keep the default inline budget");
      ResourceResultContent resource =
          assertInstanceOf(ResourceResultContent.class, success.result().contents().getFirst());
      assertEquals(
          ToolResultFinalizer.TRUNCATED_PREVIEW_MAX_UTF8_BYTES, resource.preview().length());
    }
  }

  /** 加宽内联预算不放宽终态 canonical JSON 硬上限：转义后超过 1 MiB 仍确定性 INVALID_RESULT。 */
  @Test
  void builtinReadStillFailsWhenProjectionExceedsTerminalJsonHardLimit() {
    RecordingStager store = new RecordingStager();
    // 200000 个 U+0001：UTF-8 仅 200000 字节（低于 320 KiB 内联阈值），JSON 转义后约 1.2 MiB
    String controlHeavy = "\u0001".repeat(200_000);
    ToolResult result =
        new ToolResult("call-1", List.of(new TextResultContent(controlHeavy)), false, "{}");
    // 前置事实：触发的是 canonical JSON 终态上限，而不是内联阈值
    assertTrue(
        controlHeavy.getBytes(StandardCharsets.UTF_8).length
            <= ToolResultFinalizer.READ_INLINE_MAX_UTF8_BYTES);
    assertTrue(
        ToolResultJsonCodec.exceedsEncodedUtf8Bytes(
            result, ToolResultFinalizer.MAX_TERMINAL_RESULT_UTF8_BYTES));

    ToolResultFinalizer.Outcome.Failed failed =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Failed.class,
            finalizer(store).finalizeResult(FileTool.READ_NAME, result));

    assertEquals(ToolResultFinalizer.INVALID_RESULT_KIND, failed.error().kind());
    assertTrue(store.puts.isEmpty());
  }

  /** 加宽内联预算不放宽 resourceMaxBytes 硬上限：超过业务上限仍在任何 Store I/O 前 OUTPUT_TOO_LARGE。 */
  @Test
  void builtinReadKeepsResourceHardLimit() {
    RecordingStager store = new RecordingStager();
    ToolResult oversized =
        new ToolResult("call-1", List.of(new TextResultContent("x".repeat(101))), false, "{}");

    ToolResultFinalizer.Outcome.Failed failed =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Failed.class,
            finalizer(store, () -> 100).finalizeResult(FileTool.READ_NAME, oversized));

    assertEquals(ToolResultFinalizer.OUTPUT_TOO_LARGE_KIND, failed.error().kind());
    assertTrue(store.puts.isEmpty());
  }

  /** read 的图片/二进制内容走 Resource 外化分支，不参与文本内联阈值。 */
  @Test
  void builtinReadBinaryContentStillUsesResourceBranch() {
    RecordingStager store = new RecordingStager();
    byte[] png = new byte[] {1, 2, 3};

    ToolResultFinalizer.Outcome.Success success =
        assertInstanceOf(
            ToolResultFinalizer.Outcome.Success.class,
            finalizer(store)
                .finalizeResult(
                    FileTool.READ_NAME,
                    new ToolResult(
                        "call-1",
                        List.of(new BinaryResultContent("image/png", png)),
                        false,
                        "{}")));

    assertEquals(1, store.puts.size());
    ResourceResultContent resource =
        assertInstanceOf(ResourceResultContent.class, success.result().contents().getFirst());
    assertEquals("read-result-1", resource.resource().name());
    assertNull(resource.textMetadata());
  }

  /** read header 前缀：真实格式中 header 与正文之间有一个分隔空行，正文行带右对齐行号与 {@code |} 前缀。 */
  private static String readWindow(String numberedBody) {
    return "path: /srv/project/example.ts\n"
        + "ends_with_newline: yes\n"
        + "range: 1:1-2000:30\n"
        + "lsp: supported (typescript)\n"
        + "\n"
        + numberedBody;
  }

  private static String numberedWindow(int lineCount, String unit, int unitPerLine) {
    StringBuilder sb = new StringBuilder();
    for (int line = 1; line <= lineCount; line++) {
      sb.append(String.format("%4d|", line)).append(unit.repeat(unitPerLine)).append('\n');
    }
    return sb.toString();
  }

  private static ToolResultFinalizer finalizer(RecordingStager store) {
    return finalizer(store, () -> DEFAULT_RESOURCE_MAX_BYTES);
  }

  private static ToolResultFinalizer finalizer(
      RecordingStager store, IntSupplier outputLimitBytes) {
    ToolResourceStager stager =
        stager(
            (mediaType, name, content) -> {
              store.puts.add(new RecordingStager.PutRecord(mediaType, name, content));
              return new ResourceRef(
                  ResourceRef.blobUploadUri(UUID.randomUUID()),
                  mediaType,
                  name,
                  (long) content.length,
                  sha256Hex(content));
            });
    return new ToolResultFinalizer(stager, outputLimitBytes);
  }

  @Test
  void storageStagerConvertsBinaryResourcesToBlobUploads() {
    // 生产准备器在全部 plan 校验后统一转换资源。
    List<String> stagedNames = new ArrayList<>();
    ToolResourceStager stager =
        stager(
            (mediaType, name, content) -> {
              stagedNames.add(name);
              return new ResourceRef(
                  ResourceRef.blobUploadUri(UUID.randomUUID()),
                  mediaType,
                  name,
                  (long) content.length,
                  sha256Hex(content));
            });
    ToolResultFinalizer finalizer =
        new ToolResultFinalizer(stager, () -> DEFAULT_RESOURCE_MAX_BYTES);

    ToolResultFinalizer.Outcome outcome =
        finalizer.finalizeResult(
            TOOL_NAME,
            new ToolResult(
                "call-1",
                List.of(
                    new BinaryResultContent(
                        "application/octet-stream", new byte[] {1, 2, 3}, null)),
                false,
                "{}"));

    ToolResult result =
        assertInstanceOf(ToolResultFinalizer.Outcome.Success.class, outcome).result();
    assertEquals(List.of("demo_tool-result-1"), stagedNames);
    assertTrue(
        result.contents().stream()
            .map(ResourceResultContent.class::cast)
            .allMatch(content -> content.resource().blobUploadId() != null));
  }

  @Test
  void partialStagingFailureDiscardsAlreadyPreparedResources() {
    // 第二个资源准备失败时，第一个 READY upload 必须立即请求清理；TTL 只保留为兜底。
    List<ResourceRef> discarded = new ArrayList<>();
    AtomicInteger calls = new AtomicInteger();
    ToolResourceStager stager =
        new ToolResourceStager() {
          @Override
          public ResourceRef stage(String mediaType, String name, byte[] content) {
            if (calls.incrementAndGet() == 2) {
              throw new IllegalStateException("second stage failed");
            }
            return new ResourceRef(
                ResourceRef.blobUploadUri(UUID.randomUUID()),
                mediaType,
                name,
                (long) content.length,
                sha256Hex(content));
          }

          @Override
          public void discard(ResourceRef resource) {
            discarded.add(resource);
          }
        };
    ToolResultFinalizer finalizer =
        new ToolResultFinalizer(stager, () -> DEFAULT_RESOURCE_MAX_BYTES);

    ToolResultFinalizer.Outcome outcome =
        finalizer.finalizeResult(
            TOOL_NAME,
            new ToolResult(
                "call-1",
                List.of(
                    new BinaryResultContent("application/octet-stream", new byte[] {1}),
                    new BinaryResultContent("application/octet-stream", new byte[] {2})),
                false,
                "{}"));

    assertInstanceOf(ToolResultFinalizer.Outcome.StoreFailed.class, outcome);
    assertEquals(1, discarded.size());
    assertNotNull(discarded.getFirst().blobUploadId());
  }

  /** 一次清理失败不得阻止其余清理或替换存储失败结论，并须记录对应 upload。 */
  @Test
  void cleanupFailureIsLoggedAndRemainingUploadsAreDiscarded() {
    UUID firstId = UUID.randomUUID();
    UUID secondId = UUID.randomUUID();
    AtomicInteger calls = new AtomicInteger();
    List<UUID> discarded = new ArrayList<>();
    ToolResourceStager stager =
        new ToolResourceStager() {
          @Override
          public ResourceRef stage(String mediaType, String name, byte[] content) {
            int call = calls.incrementAndGet();
            if (call == 3) {
              throw new IllegalStateException("stage failed");
            }
            return new ResourceRef(
                ResourceRef.blobUploadUri(call == 1 ? firstId : secondId),
                mediaType,
                name,
                (long) content.length,
                sha256Hex(content));
          }

          @Override
          public void discard(ResourceRef resource) {
            discarded.add(resource.blobUploadId());
            if (resource.blobUploadId().equals(secondId)) {
              throw new IllegalStateException("private detail");
            }
          }
        };
    Logger logger = (Logger) LoggerFactory.getLogger(ToolResultFinalizer.class);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
    try {
      ToolResultFinalizer.Outcome outcome =
          new ToolResultFinalizer(stager, () -> DEFAULT_RESOURCE_MAX_BYTES)
              .finalizeResult(
                  TOOL_NAME,
                  new ToolResult(
                      "call-1",
                      List.of(
                          new BinaryResultContent("application/octet-stream", new byte[] {1}),
                          new BinaryResultContent("application/octet-stream", new byte[] {2}),
                          new BinaryResultContent("application/octet-stream", new byte[] {3})),
                      false,
                      "{}"));
      assertInstanceOf(ToolResultFinalizer.Outcome.StoreFailed.class, outcome);
      assertEquals(List.of(secondId, firstId), discarded);
      assertEquals(1, logs.list.size());
      ILoggingEvent event = logs.list.getFirst();
      assertEquals(Level.WARN, event.getLevel());
      assertTrue(event.getFormattedMessage().contains(secondId.toString()));
      assertTrue(event.getFormattedMessage().contains("IllegalStateException"));
      assertFalse(event.getFormattedMessage().contains("private detail"));
      assertNull(event.getThrowableProxy());
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
  }

  /** 生产 staging 清理失败仍交由过期回收，日志只包含安全上下文。 */
  @Test
  void storageStagerLogsDiscardFailureWithoutThrowing() {
    UUID uploadId = UUID.randomUUID();
    StorageUploadService uploadService = mock(StorageUploadService.class);
    doNothing()
        .doThrow(new IllegalStateException("private detail"))
        .when(uploadService)
        .delete(uploadId);
    ResourceRef resource =
        new ResourceRef(
            ResourceRef.blobUploadUri(uploadId), "image/png", "image", 1L, "a".repeat(64));
    StorageUploadToolResourceStager stager =
        new StorageUploadToolResourceStager(uploadService, () -> 100);
    Logger logger = (Logger) LoggerFactory.getLogger(StorageUploadToolResourceStager.class);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
    try {
      assertDoesNotThrow(() -> stager.discard(resource));
      assertTrue(logs.list.isEmpty());
      assertDoesNotThrow(() -> stager.discard(resource));
      verify(uploadService, times(2)).delete(uploadId);
      assertEquals(1, logs.list.size());
      ILoggingEvent event = logs.list.getFirst();
      assertEquals(Level.WARN, event.getLevel());
      assertTrue(event.getFormattedMessage().contains(uploadId.toString()));
      assertTrue(event.getFormattedMessage().contains("IllegalStateException"));
      assertFalse(event.getFormattedMessage().contains("private detail"));
      assertNull(event.getThrowableProxy());
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
  }

  private static ToolResourceStager stager(StagingFunction stagingFunction) {
    return new ToolResourceStager() {
      @Override
      public ResourceRef stage(String mediaType, String name, byte[] content) {
        return stagingFunction.stage(mediaType, name, content);
      }

      @Override
      public void discard(ResourceRef resource) {}
    };
  }

  @FunctionalInterface
  private interface StagingFunction {
    ResourceRef stage(String mediaType, String name, byte[] content);
  }

  /** 记录 finalizer 交给 staging 的全部内容。 */
  private static final class RecordingStager {
    record PutRecord(String mediaType, String name, byte[] content) {}

    final List<PutRecord> puts = new ArrayList<>();
  }

  private static String sha256Hex(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException error) {
      throw new AssertionError(error);
    }
  }
}
