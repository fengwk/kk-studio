package fun.fengwk.kkstudio.harness.tool.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextArtifactMetadata;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.spi.ToolResultSizeLimits;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

class ToolResultJsonCodecTest {

  /** 每种可持久化的 Tool 内容变体都支持 round-trip。 */
  @Test
  void roundTripsTextAndJsonContents() {
    ToolResult source =
        new ToolResult(
            "call",
            List.of(
                new TextResultContent("text"),
                new JsonResultContent("{\"answer\":42}"),
                new ResourceResultContent(
                    new ResourceRef("https://example.com/a", "text/plain", null, null, null))),
            true,
            "{\"code\":7}");

    ToolResult decoded = ToolResultJsonCodec.decode(ToolResultJsonCodec.encode(source));

    assertEquals("call", decoded.toolCallId());
    assertEquals(true, decoded.error());
    assertEquals("{\"code\":7}", decoded.detailsJson());
    assertEquals("text", ((TextResultContent) decoded.contents().get(0)).text());
    assertEquals("{\"answer\":42}", ((JsonResultContent) decoded.contents().get(1)).json());
    assertEquals(
        "https://example.com/a",
        ((ResourceResultContent) decoded.contents().get(2)).resource().uri());
  }

  /** 空的成功结果仍然有效，包括可选的默认 details 对象。 */
  @Test
  void roundTripsEmptySuccessfulResult() {
    ToolResult decoded =
        ToolResultJsonCodec.decode(
            ToolResultJsonCodec.encode(new ToolResult("call", List.of(), false, "{}")));

    assertEquals(List.of(), decoded.contents());
    assertEquals(false, decoded.error());
    assertEquals("{}", decoded.detailsJson());
  }

  /** Resource 内容在所有引用字段和 preview 均有值时支持 round-trip。 */
  @Test
  void roundTripsResourceContentWithAllFields() {
    ResourceRef resource =
        new ResourceRef(
            "data:text/plain,hello",
            "text/plain",
            "hello.txt",
            5L,
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824");
    ToolResult decoded =
        ToolResultJsonCodec.decode(
            ToolResultJsonCodec.encode(
                new ToolResult(
                    "call",
                    List.of(new ResourceResultContent(resource, "hello preview")),
                    false,
                    "{}")));

    ResourceResultContent decodedResource = (ResourceResultContent) decoded.contents().getFirst();
    assertEquals(resource, decodedResource.resource());
    assertEquals("hello preview", decodedResource.preview());
    assertNull(decodedResource.textMetadata());
  }

  /** Resource 的 textMetadata 必须完整 round-trip：tree/stream 编码与解码都不能静默丢失它。 */
  @Test
  void roundTripsResourceContentWithTextMetadata() {
    TextArtifactMetadata metadata = new TextArtifactMetadata(12L, 3L);
    ResourceRef resource =
        new ResourceRef(
            "data:text/plain,hello",
            "text/plain",
            "hello.txt",
            5L,
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824");
    ToolResult source =
        new ToolResult(
            "call", List.of(new ResourceResultContent(resource, "preview", metadata)), false, "{}");

    ToolResult decoded = ToolResultJsonCodec.decode(ToolResultJsonCodec.encode(source));

    assertEquals("call", decoded.toolCallId());
    assertEquals("{}", decoded.detailsJson());
    assertEquals(
        new ResourceResultContent(resource, "preview", metadata), decoded.contents().getFirst());
  }

  /** 流式字节计数必须把 textMetadata 计入，与 encode 的树编码在临界点精确一致。 */
  @Test
  void exceedsEncodedUtf8BytesMatchesEncodeExactlyForResourceTextMetadata() {
    ToolResult result =
        new ToolResult(
            "call",
            List.of(
                new ResourceResultContent(
                    new ResourceRef(
                        "https://example.com/a",
                        "text/plain",
                        "a.txt",
                        5L,
                        "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"),
                    "preview",
                    new TextArtifactMetadata(5L, 1L))),
            false,
            "{}");
    int exact = ToolResultJsonCodec.encode(result).getBytes(StandardCharsets.UTF_8).length;
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact));
    assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact - 1));
  }

  /** textMetadata 结构非法时必须严格拒绝：缺字段、多字段、类型错误、负数都不能被静默吞掉。 */
  @Test
  void rejectsMalformedTextMetadata() {
    String base =
        "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"resource\","
            + "\"uri\":\"https://example.com/a\",\"mediaType\":\"text/plain\","
            + "\"name\":null,\"size\":null,\"sha256\":null";
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                base + ",\"textMetadata\":{\"totalBytes\":1}}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                base
                    + ",\"textMetadata\":{\"totalBytes\":1,\"totalLines\":1,\"extra\":2}}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                base
                    + ",\"textMetadata\":{\"totalBytes\":\"x\",\"totalLines\":1}}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                base
                    + ",\"textMetadata\":{\"totalBytes\":-1,\"totalLines\":1}}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                base
                    + ",\"textMetadata\":{\"totalBytes\":1,\"totalLines\":-1}}],\"error\":false,\"details\":{}}"));
  }

  /** Resource 内容编码为扁平的精确字段，缺失的可选字段使用 JSON null。 */
  @Test
  void encodesFlatExactResourceFieldsWithJsonNulls() {
    ToolResult source =
        new ToolResult(
            "call",
            List.of(
                new ResourceResultContent(
                    new ResourceRef("https://example.com/a", "text/plain", null, null, null))),
            false,
            "{}");

    assertEquals(
        "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"resource\","
            + "\"uri\":\"https://example.com/a\",\"mediaType\":\"text/plain\","
            + "\"name\":null,\"size\":null,\"sha256\":null}],\"error\":false,\"details\":{}}",
        ToolResultJsonCodec.encode(source));
  }

  /** Resource 内容反序列化拒绝非法字段结构与错误类型。 */
  @Test
  void decodesResourceContentWithNullFieldsAndRejectsBadTypes() {
    ToolResult decoded =
        ToolResultJsonCodec.decode(
            "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"resource\","
                + "\"uri\":\"https://example.com/a\",\"mediaType\":\"text/plain\","
                + "\"name\":null,\"size\":null,\"sha256\":null}],\"error\":false,\"details\":{}}");
    ResourceResultContent content = (ResourceResultContent) decoded.contents().getFirst();
    assertEquals("https://example.com/a", content.resource().uri());
    assertEquals("text/plain", content.resource().mediaType());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"resource\","
                    + "\"uri\":\"https://example.com/a\",\"mediaType\":\"text/plain\","
                    + "\"name\":null,\"size\":\"big\",\"sha256\":null}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"resource\","
                    + "\"uri\":\"https://example.com/a\",\"mediaType\":\"text/plain\","
                    + "\"name\":5,\"size\":null,\"sha256\":null}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"resource\","
                    + "\"uri\":\"https://example.com/a\",\"mediaType\":\"text/plain\","
                    + "\"name\":null,\"size\":null,\"sha256\":5}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"resource\","
                    + "\"uri\":\"https://example.com/a\",\"mediaType\":\"text/plain\","
                    + "\"name\":null,\"size\":null,\"sha256\":null,\"extra\":1}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"resource\","
                    + "\"uri\":\"https://example.com/a\",\"mediaType\":\"text/plain\","
                    + "\"name\":null,\"size\":null,\"sha256\":null,\"preview\":5}],\"error\":false,\"details\":{}}"));
    // 非法 URI / mediaType 由 ResourceRef 构造校验在 codec 边界同样生效。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"resource\","
                    + "\"uri\":\"http://EXAMPLE.com/a\",\"mediaType\":\"text/plain\","
                    + "\"name\":null,\"size\":null,\"sha256\":null}],\"error\":false,\"details\":{}}"));
  }

  @Test
  void roundTripsEmptyTextContentProducedByWorkerNormalization() {
    ToolResult decoded =
        ToolResultJsonCodec.decode(
            ToolResultJsonCodec.encode(
                new ToolResult("call", List.of(new TextResultContent("")), false, "{}")));

    assertEquals("", ((TextResultContent) decoded.contents().getFirst()).text());
  }

  /** 持久化结果输入采用严格校验，防止格式错误的 journal 数据成为 Session 消息。 */
  @Test
  void rejectsMalformedOrUnknownContents() {
    assertThrows(IllegalArgumentException.class, () -> ToolResultJsonCodec.decode("[]"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[],\"error\":false,\"details\":[]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"unknown\"}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"text\",\"text\":1}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"json\"}],\"error\":false,\"details\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolResultJsonCodec.decode(
                "{\"toolCallId\":\"call\",\"contents\":[{\"type\":\"text\",\"text\":\"x\",\"extra\":1}],\"error\":false,\"details\":{}}"));
  }

  /** 超过 maxBytes 判定超限，未超限判定不超限；且边界精确（恰好等于 exact 时为 false，少一字节为 true）。 */
  @Test
  void exceedsEncodedUtf8BytesMatchesExactByteBoundaries() {
    ToolResult ascii =
        new ToolResult(
            "call-1",
            List.of(new TextResultContent("hello"), new JsonResultContent("{\"a\":1}")),
            false,
            "{}");
    int asciiExact = ToolResultJsonCodec.encode(ascii).getBytes(StandardCharsets.UTF_8).length;
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(ascii, asciiExact));
    assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(ascii, asciiExact - 1));
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(ascii, asciiExact + 1));

    // 多字节 UTF-8 文本：按字节计算而非字符数。
    ToolResult cjk =
        new ToolResult(
            "call-1",
            List.of(new TextResultContent("你好世界"), new JsonResultContent("{\"k\":\"测试\"}")),
            false,
            "{}");
    int cjkExact = ToolResultJsonCodec.encode(cjk).getBytes(StandardCharsets.UTF_8).length;
    assertTrue(cjkExact > ToolResultJsonCodec.encode(cjk).length());
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(cjk, cjkExact));
    assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(cjk, cjkExact - 1));

    assertThrows(
        IllegalArgumentException.class,
        () -> ToolResultJsonCodec.exceedsEncodedUtf8Bytes(ascii, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolResultJsonCodec.exceedsEncodedUtf8Bytes(ascii, -1));
    assertThrows(
        NullPointerException.class, () -> ToolResultJsonCodec.exceedsEncodedUtf8Bytes(null, 1024));
  }

  /** emoji（4 字节 UTF-8）内容在流式计数下与 encode 的字节长度精确一致。 */
  @Test
  void exceedsEncodedUtf8BytesCountsEmojiBytesExactly() {
    ToolResult result = new ToolResult("call", List.of(new TextResultContent("😀🚀")), false, "{}");
    int exact = ToolResultJsonCodec.encode(result).getBytes(StandardCharsets.UTF_8).length;

    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact));
    assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact - 1));
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact + 1));
  }

  /** 超大文本：bounded 输出在中止点停止（不物化完整编码副本），仍返回正确判定。 */
  @Test
  void exceedsEncodedUtf8BytesStopsAtLimitOnHugeText() {
    ToolResult huge =
        new ToolResult(
            "call", List.of(new TextResultContent("a".repeat(24 * 1024 * 1024))), false, "{}");
    assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(huge, 16 * 1024 * 1024));
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(huge, 24 * 1024 * 1024 + 1024));
  }

  /** 64 条 1 MiB json 内容：bounded 直接序列化逐内容流式复制，不构造完整 contents 树；超 16 MiB 判定超限，足够大上限时不超限。 */
  @Test
  void exceedsEncodedUtf8BytesStaysBoundedForManyHugeJsonContents() {
    String oneMiBJson = "{\"a\":\"" + "a".repeat(JsonResultContent.MAX_JSON_UTF8_BYTES - 8) + "\"}";
    List<ResultContent> contents = new ArrayList<>();
    for (int index = 0; index < ToolResult.MAX_CONTENT_ITEMS; index++) {
      contents.add(new JsonResultContent(oneMiBJson));
    }
    ToolResult huge = new ToolResult("call", contents, false, "{}");
    assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(huge, 16 * 1024 * 1024));
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(huge, 64 * 1024 * 1024 + 4096));
  }

  /** 恰好 64 条小内容：bounded 判定与 {@link #encode} 的 UTF-8 字节长度在临界点精确一致（64 条全量内容也不依赖完整树）。 */
  @Test
  void exceedsEncodedUtf8BytesMatchesEncodeExactlyForMaxItemCount() {
    List<ResultContent> contents = new ArrayList<>();
    for (int index = 0; index < ToolResult.MAX_CONTENT_ITEMS; index++) {
      contents.add(new TextResultContent("x"));
    }
    ToolResult result = new ToolResult("call", contents, true, "{\"k\":\"v\"}");
    int exact = ToolResultJsonCodec.encode(result).getBytes(StandardCharsets.UTF_8).length;
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact));
    assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact - 1));
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact + 1));
  }

  /** text/json/resource/details 全类型混合：逐字段直写与 {@link #encode} 的 UTF-8 字节长度精确一致（含 null 可选字段）。 */
  @Test
  void exceedsEncodedUtf8BytesMatchesEncodeExactlyForAllContentKinds() {
    ToolResult result =
        new ToolResult(
            "call",
            List.of(
                new TextResultContent("你好"),
                new JsonResultContent("{\"nested\":[1,2,{\"s\":\"x\\ny\"}],\"f\":3.14}"),
                new ResourceResultContent(
                    new ResourceRef(
                        "https://example.com/a",
                        "text/plain",
                        "a.txt",
                        5L,
                        "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"),
                    "preview 你好"),
                new ResourceResultContent(
                    new ResourceRef("https://example.com/b", "text/plain", null, null, null))),
            true,
            "{\"error\":\"boom\",\"arr\":[null,true]}");
    int exact = ToolResultJsonCodec.encode(result).getBytes(StandardCharsets.UTF_8).length;
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact));
    assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact - 1));
  }

  @Test
  void countsExpandedExponentArraysAcrossContentsAndDetails() {
    for (int limit :
        List.of(
            ToolResultSizeLimits.MAX_PARTIAL_RESULT_UTF8_BYTES,
            ToolResultSizeLimits.MAX_TERMINAL_RESULT_UTF8_BYTES)) {
      // 1e5 编码为 1E+5。两份分别略低于预算的一半，加第三份才越界。
      String block = "{\"values\":[" + "1e5,".repeat(limit / 10 - 32) + "0]}";
      var item = new JsonResultContent(block);
      var within = new ToolResult("call", List.of(item), false, block);
      var over = new ToolResult("call", List.of(item, item), false, block);
      String encoded = checkCountingBoundary(within);
      assertTrue(encoded.getBytes(StandardCharsets.UTF_8).length <= limit);
      assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(within, limit));
      assertEquals(encoded, ToolResultJsonCodec.encode(ToolResultJsonCodec.decode(encoded)));
      assertTrue(checkCountingBoundary(over).getBytes(StandardCharsets.UTF_8).length > limit);
      assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(over, limit));
    }
  }

  @Test
  void expandedSingleFieldBeyondDecodeLimitAlreadyExceedsTerminalBudget() {
    int limit = ToolResultSizeLimits.MAX_TERMINAL_RESULT_UTF8_BYTES;
    String block = "{\"values\":[" + "1e5,".repeat(limit / 5) + "0]}";
    for (var result :
        List.of(
            new ToolResult("call", List.of(new JsonResultContent(block)), false, "{}"),
            new ToolResult("call", List.of(new TextResultContent("ok")), false, block))) {
      String encoded = checkCountingBoundary(result);
      assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, limit));
      assertThrows(IllegalArgumentException.class, () -> ToolResultJsonCodec.decode(encoded));
    }
  }

  private static String checkCountingBoundary(ToolResult result) {
    String encoded = ToolResultJsonCodec.encode(result);
    int exact = encoded.getBytes(StandardCharsets.UTF_8).length;
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact));
    assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(result, exact - 1));
    return encoded;
  }

  /**
   * 超 double 范围、下溢与高精度 decimal 必须经严格 JSON 语义精确还原：encode→decode 后与原始 JSON 读树相等，不得出现 Infinity 或下溢成
   * 0；bounded 计数的 UTF-8 字节必须与 encode 在 exact / exact±1 完全一致。
   */
  @Test
  void preservesExactDecimalNumbersAcrossEncodeDecodeAndCounting() {
    String decimals =
        "{\"big\":1e309,\"tiny\":1e-324,\"precise\":0.12345678901234567890123456789,"
            + "\"wholeBig\":123456789012345678901234567890}";
    ToolResult source =
        new ToolResult("call", List.of(new JsonResultContent(decimals)), false, decimals);

    String encoded = ToolResultJsonCodec.encode(source);
    assertFalse(encoded.contains("Infinity"), encoded);
    assertFalse(encoded.contains("NaN"), encoded);

    ToolResult decoded = ToolResultJsonCodec.decode(encoded);
    JsonNode expected = JsonValues.readTree(decimals);
    JsonNode decodedJson =
        JsonValues.readTree(((JsonResultContent) decoded.contents().getFirst()).json());
    assertEquals(expected, decodedJson);
    assertEquals(expected, JsonValues.readTree(decoded.detailsJson()));
    // 下溢不得变成 0，超范围不得变成 Infinity：两侧都按精确 decimal 读回。
    assertTrue(decodedJson.get("tiny").isNumber());
    assertTrue(decodedJson.get("big").isNumber());
    assertTrue(decodedJson.get("precise").isNumber());

    int exact = encoded.getBytes(StandardCharsets.UTF_8).length;
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(source, exact));
    assertTrue(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(source, exact - 1));
    assertFalse(ToolResultJsonCodec.exceedsEncodedUtf8Bytes(source, exact + 1));
  }
}
