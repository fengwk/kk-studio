package fun.fengwk.kkstudio.harness.codec;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.JsonMessageContent;
import fun.fengwk.kkstudio.harness.api.session.NativeAssistantBlockContent;
import fun.fengwk.kkstudio.harness.api.session.RedactedThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempFileMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempReceiptMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayAffinity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.math.BigInteger;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Shared 严格 AgentMessage/content codec：canonical 顺序、round-trip 与 boundary 拒绝。 */
class AgentMessageJsonCodecTest {

  private static final ObjectMapper MAPPER = HarnessJson.STRICT;

  private final AgentMessageJsonCodec codec = new AgentMessageJsonCodec();

  /** 文本输入按严格 mapper 读成节点再走 node API：duplicate field、trailing token 与空白输入都被拒绝。 */
  private static AgentMessage decode(String json) {
    Objects.requireNonNull(json, "json");
    JsonNode root;
    try {
      root = MAPPER.readTree(json);
    } catch (JacksonException error) {
      throw new IllegalArgumentException("malformed agent message JSON", error);
    }
    if (root == null || root.isMissingNode()) {
      throw new IllegalArgumentException("malformed agent message JSON");
    }
    return new AgentMessageJsonCodec().decodeNode(root);
  }

  private static String encode(AgentMessage message) {
    return MAPPER.writeValueAsString(new AgentMessageJsonCodec().encodeNode(message));
  }

  private static final UUID TIER_FILE_TOKEN =
      UUID.fromString("0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01");

  @Test
  void roundTripsAllContentTypes() {
    AgentMessage message =
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(
                new TextMessageContent("answer"),
                new ThinkingMessageContent("reasoning"),
                new JsonMessageContent("[1,{\"ok\":true}]"),
                new ToolCallMessageContent("call-1", "read", "read", "{\"path\":\"README.md\"}"),
                ResourceMessageContent.media(
                    UUID.fromString("0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01"),
                    "hello.txt",
                    "preview",
                    null),
                ResourceMessageContent.externalizedText(
                    UUID.fromString("0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01"),
                    "tool-result.txt",
                    100L,
                    5L,
                    "preview")));

    assertEquals(message, decode(encode(message)));
    assertEquals(message, codec.decodeNode(codec.encodeNode(message)));
  }

  @Test
  void roundTripsBlockNativeFieldsAndRedactedThinking() {
    ProviderBlockData blockData =
        new ProviderBlockData(
            ProviderReplayFormat.ANTHROPIC_MESSAGES,
            new ProviderReplayAffinity(ProviderType.ANTHROPIC, "claude", "claude-sonnet"),
            "signed-block",
            null,
            null,
            HarnessJson.STRICT.createObjectNode());
    AgentMessage message =
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(
                new ThinkingMessageContent("reasoning", blockData),
                new RedactedThinkingMessageContent("opaque-data", null),
                new NativeAssistantBlockContent(
                    "web_search_call",
                    new ProviderBlockData(
                        ProviderReplayFormat.OPENAI_RESPONSES,
                        new ProviderReplayAffinity(
                            ProviderType.OPENAI_RESPONSES, "openai", "gpt-5"),
                        null,
                        null,
                        "search-1",
                        "web_search_call",
                        null,
                        false,
                        HarnessJson.STRICT.createObjectNode()))));

    AgentMessage decoded = decode(encode(message));
    assertEquals(message, decoded);
    ProviderBlockData decodedThinkingData =
        ((ThinkingMessageContent) decoded.contents().getFirst()).providerBlockData();
    assertEquals("signed-block", decodedThinkingData.signature());
    assertTrue(decodedThinkingData.nativeFields().isEmpty());
    ProviderBlockData decodedNativeData =
        ((NativeAssistantBlockContent) decoded.contents().get(2)).providerBlockData();
    assertEquals("search-1", decodedNativeData.itemId());
    assertEquals("web_search_call", decodedNativeData.itemType());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new AgentMessage(
                AgentMessageRole.USER, List.of(new TextMessageContent("x", blockData))));
  }

  @Test
  void roundTripsToolMessageAndNestedContents() {
    AgentMessage message =
        new AgentMessage(
            AgentMessageRole.TOOL,
            List.of(
                new ToolResultMessageContent(
                    "call-1",
                    "read",
                    "read",
                    List.of(
                        new TextMessageContent("ok"),
                        ResourceMessageContent.media(
                            UUID.fromString("0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01"), "result.txt"),
                        new JsonMessageContent("{}")),
                    false,
                    "{\"exitCode\":0}")));

    assertEquals(message, decode(encode(message)));
  }

  @Test
  void encodesCanonicalFieldOrder() {
    assertEquals(
        "{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"hello\"}]}",
        encode(new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello")))));
    assertEquals(
        "{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"tool_call\",\"toolCallId\":\"call-1\","
            + "\"toolName\":\"read\",\"rendererKey\":\"read\","
            + "\"argumentsJson\":\"{\\\"path\\\":\\\"README.md\\\"}\","
            + "\"historyAction\":null}]}",
        encode(
            new AgentMessage(
                AgentMessageRole.ASSISTANT,
                List.of(
                    new ToolCallMessageContent(
                        "call-1", "read", "read", "{\"path\":\"README.md\"}")))));
    assertEquals(
        "{\"role\":\"TOOL\",\"contents\":[{\"type\":\"tool_result\",\"toolCallId\":\"call-1\","
            + "\"toolName\":\"read\",\"rendererKey\":\"read\","
            + "\"contents\":[{\"type\":\"text\",\"text\":\"ok\"}],"
            + "\"error\":false,\"detailsJson\":\"{}\"}]}",
        encode(
            new AgentMessage(
                AgentMessageRole.TOOL,
                List.of(
                    new ToolResultMessageContent(
                        "call-1",
                        "read",
                        "read",
                        List.of(new TextMessageContent("ok")),
                        false,
                        "{}")))));
    // resource 是扁平精确字段：fileToken/name 必须显式写出，可空 totals/preview/imageTier 字段显式写出为 JSON null。
    assertEquals(
        "{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"resource\","
            + "\"fileToken\":\"0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01\","
            + "\"name\":\"a.txt\",\"totalBytes\":null,\"totalLines\":null,\"preview\":null,"
            + "\"imageTier\":null,\"originalWidth\":null,\"originalHeight\":null,"
            + "\"displayWidth\":null,\"displayHeight\":null}]}",
        encode(
            new AgentMessage(
                AgentMessageRole.ASSISTANT,
                List.of(
                    ResourceMessageContent.media(
                        UUID.fromString("0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01"), "a.txt")))));
  }

  @Test
  void roundTripsFrozenToolCallHistoryAction() {
    // The frozen action survives durable encoding while the obsolete environment snapshot is
    // absent.
    AgentMessage message =
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(
                new ToolCallMessageContent(
                    "call-1", "fs_read", "fs.read", "{\"path\":\"a.txt\"}", "read a.txt"),
                new ToolCallMessageContent("call-2", "bash", "bash", "{}")));
    String encoded = encode(message);
    assertFalse(encoded.contains("environmentName"));
    assertEquals(message, decode(encoded));
    ToolCallMessageContent decoded = (ToolCallMessageContent) decode(encoded).contents().get(0);
    assertEquals("read a.txt", decoded.historyAction());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"tool_call\","
                    + "\"toolCallId\":\"c\",\"toolName\":\"t\",\"rendererKey\":\"t\","
                    + "\"argumentsJson\":\"{}\",\"historyAction\":null,\"environmentName\":null}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"tool_call\","
                    + "\"toolCallId\":\"c\",\"toolName\":\"t\",\"rendererKey\":\"t\","
                    + "\"argumentsJson\":\"{}\",\"historyAction\":\" \"}]}"));
  }

  @Test
  void roundTripsResourceWithPreviewAndAllowsEmptyTextAndThinking() {
    AgentMessage resource =
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(
                ResourceMessageContent.media(
                    UUID.fromString("0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01"),
                    "hello.txt",
                    "preview",
                    null)));
    AgentMessage emptyText =
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(new TextMessageContent(""), new ThinkingMessageContent("")));

    assertEquals(resource, decode(encode(resource)));
    assertEquals(emptyText, decode(encode(emptyText)));
  }

  /** 意图：档位是 durable 事实，必须用 wire 名称无损往返；未知名称、枚举名与缺失字段都显式拒绝（绝不静默套用默认档位）。 */
  @Test
  void roundTripsDurableImageInputTiers() {
    for (ImageInputTier tier : ImageInputTier.values()) {
      AgentMessage message =
          new AgentMessage(
              AgentMessageRole.ASSISTANT,
              List.of(ResourceMessageContent.media(TIER_FILE_TOKEN, "photo.png", "preview", tier)));

      String json = encode(message);

      assertTrue(
          json.contains("\"imageTier\":\"" + tier.wireName() + "\""),
          "durable JSON 必须写出档位 wire 名称：" + json);
      assertEquals(message, decode(json));
      assertEquals(message, codec.decodeNode(codec.encodeNode(message)));
    }

    // 枚举名、未知名称与非文本取值都不是合法 durable 事实。
    for (String wireName : List.of("P720", "720p", "4K", "")) {
      assertThrows(
          IllegalArgumentException.class, () -> decodeResourceWithTier(wireName), wireName);
    }
    assertThrows(IllegalArgumentException.class, () -> decodeResourceWithTier("720"));
    // 缺失字段 fail closed：历史 payload 不会被静默解释成某个档位。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"resource\","
                    + "\"fileToken\":\"0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01\","
                    + "\"name\":\"photo.png\",\"totalBytes\":null,\"totalLines\":null,"
                    + "\"preview\":null}]}"));
  }

  /** 意图：durable payload 只保存 blob 引用与档位，绝不携带内联媒体（无 Base64、无 data URI、无 URL）。 */
  @Test
  void durableEncodingCarriesNoInlineMedia() {
    String json =
        encode(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(
                    ResourceMessageContent.media(
                        TIER_FILE_TOKEN, "photo.png", "preview", ImageInputTier.P1080),
                    ResourceMessageContent.media(
                        TIER_FILE_TOKEN, "original.png", null, ImageInputTier.ORIGINAL))));

    assertFalse(json.contains("base64"), json);
    assertFalse(json.contains("data:"), json);
    assertFalse(json.contains("http"), json);
  }

  /** 意图：请求形态（幂等哈希输入）携带客户端冻结的档位；不同档位是不同请求，且 ATTACHMENT 永不进入 durable payload。 */
  @Test
  void requestFormCarriesFrozenAttachmentTierAndStaysTransient() {
    Long uploadId = TestIds.id(9007199254740993L);
    String p720 =
        codec.encodeRequestNode(attachmentMessage(uploadId, ImageInputTier.P720)).toString();
    String p1080 =
        codec.encodeRequestNode(attachmentMessage(uploadId, ImageInputTier.P1080)).toString();

    assertTrue(p720.contains("\"imageTier\":\"720P\""), p720);
    assertNotEquals(p720, p1080, "同一 upload 的不同档位必须产生不同请求形态");
    // 未选择档位：请求形态显式为 null，默认档位由命令接受边界决定。
    assertTrue(
        codec
            .encodeRequestNode(attachmentMessage(uploadId, null))
            .toString()
            .contains("\"imageTier\":null"));

    assertThrows(
        IllegalArgumentException.class,
        () -> encode(attachmentMessage(uploadId, ImageInputTier.P720)));
    assertThrows(
        IllegalArgumentException.class, () -> codec.encodeNode(attachmentMessage(uploadId, null)));
  }

  private static AgentMessage attachmentMessage(Long uploadId, ImageInputTier tier) {
    return new AgentMessage(
        AgentMessageRole.USER, List.of(new AttachmentMessageContent(uploadId, tier)));
  }

  private AgentMessage decodeResourceWithTier(String imageTierJsonValue) {
    return decode(
        "{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"resource\","
            + "\"fileToken\":\"0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01\","
            + "\"name\":\"photo.png\",\"totalBytes\":null,\"totalLines\":null,"
            + "\"preview\":null,\"imageTier\":"
            + imageTierJsonValue
            + ",\"originalWidth\":null,\"originalHeight\":null,"
            + "\"displayWidth\":null,\"displayHeight\":null"
            + "}]}");
  }

  @Test
  void tempReceiptIsRequestOnlyButPublishedFileIsDurable() {
    Long id = TestIds.id(9007199254740993L);
    var request =
        new AgentMessage(AgentMessageRole.USER, List.of(new TempReceiptMessageContent(id)));
    JsonNode item = codec.encodeRequestNode(request).at("/contents/0");
    assertEquals("temp_attachment", item.get("type").asString());
    assertEquals(id.toString(), item.get("receiptId").stringValue());
    assertThrows(IllegalArgumentException.class, () -> codec.encodeNode(request));
    var published =
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(new TempFileMessageContent(id, "a.txt", ".kk-studio/temp/a.txt")));
    assertEquals(published, decode(encode(published)));
  }

  @Test
  void rejectsOverflowingResourceNumbers() {
    UUID token = UUID.fromString("0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01");
    var text =
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(new ResourceMessageContent(token, "a.txt", Long.MAX_VALUE, 1L, null, null)));
    var image =
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(
                ResourceMessageContent.media(
                    token, "a.png", null, ImageInputTier.P720, Integer.MAX_VALUE, 1, 1, 1)));
    BigInteger wrapsToOne = BigInteger.ONE.shiftLeft(64).add(BigInteger.ONE);
    assertEquals(text, decode(encode(text)));
    assertEquals(image, decode(encode(image)));
    var textNode = codec.encodeNode(text);
    var imageNode = codec.encodeNode(image);
    ((ObjectNode) imageNode.at("/contents/0")).put("originalWidth", Integer.MAX_VALUE + 1L);
    assertThrows(IllegalArgumentException.class, () -> decode(imageNode.toString()));
    ((ObjectNode) textNode.at("/contents/0")).put("totalBytes", wrapsToOne);
    ((ObjectNode) imageNode.at("/contents/0")).put("originalWidth", wrapsToOne);
    assertAll(
        () -> assertThrows(IllegalArgumentException.class, () -> decode(textNode.toString())),
        () -> assertThrows(IllegalArgumentException.class, () -> decode(imageNode.toString())));
  }

  @Test
  void resourceDimensionsRoundTripInDurableHistory() {
    AgentMessage image =
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(
                ResourceMessageContent.media(
                    UUID.fromString("0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01"),
                    "photo.png",
                    null,
                    ImageInputTier.P720,
                    4032,
                    3024,
                    1280,
                    960)));

    String encoded = encode(image);

    assertTrue(encoded.contains("\"originalWidth\":4032"), encoded);
    assertTrue(encoded.contains("\"displayHeight\":960"), encoded);
    assertEquals(image, decode(encoded));
  }

  @Test
  void rejectsDuplicateFieldsAndTrailingTokens() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"x\"}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> decode("{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"x\"}]} {}"));
  }

  @Test
  void rejectsMalformedNullOrWrongRootJson() {
    assertThrows(IllegalArgumentException.class, () -> decode("{"));
    assertThrows(IllegalArgumentException.class, () -> decode(""));
    assertThrows(IllegalArgumentException.class, () -> decode("null"));
    assertThrows(IllegalArgumentException.class, () -> decode("[]"));
    assertThrows(NullPointerException.class, () -> decode(null));
    assertThrows(NullPointerException.class, () -> encode(null));
    assertThrows(NullPointerException.class, () -> codec.encodeNode(null));
    assertThrows(NullPointerException.class, () -> codec.decodeNode(null));
  }

  @Test
  void rejectsUnknownRoleAndContentType() {
    assertThrows(
        IllegalArgumentException.class,
        () -> decode("{\"role\":\"FOO\",\"contents\":[{\"type\":\"text\",\"text\":\"x\"}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> decode("{\"role\":\"USER\",\"contents\":[{\"type\":\"document\",\"url\":\"x\"}]}"));
  }

  @Test
  void rejectsMissingOrWrongTypedMessageFields() {
    assertThrows(IllegalArgumentException.class, () -> decode("{\"role\":\"USER\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> decode("{\"role\":1,\"contents\":[{\"type\":\"text\",\"text\":\"x\"}]}"));
    assertThrows(
        IllegalArgumentException.class, () -> decode("{\"role\":\"USER\",\"contents\":{}}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> decode("{\"role\":\"USER\",\"contents\":[{\"text\":\"x\"}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> decode("{\"role\":\"USER\",\"contents\":[{\"type\":5,\"text\":\"x\"}]}"));
    assertThrows(
        IllegalArgumentException.class, () -> decode("{\"role\":\"USER\",\"contents\":[]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":\"x\",\"extra\":1}]}"));
  }

  @Test
  void rejectsWrongTypedOrBlankContentFields() {
    assertThrows(
        IllegalArgumentException.class,
        () -> decode("{\"role\":\"USER\",\"contents\":[{\"type\":\"text\"}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> decode("{\"role\":\"USER\",\"contents\":[{\"type\":\"text\",\"text\":5}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> decode("{\"role\":\"USER\",\"contents\":[{\"type\":\"thinking\",\"text\":5}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"contents\":[{\"type\":\"resource\",\"fileToken\":\"x\","
                    + "\"name\":\"a\",\"totalBytes\":null,\"totalLines\":null,\"preview\":null}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"contents\":[{\"type\":\"resource\","
                    + "\"fileToken\":\"0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01\","
                    + "\"name\":null,\"totalBytes\":null,\"totalLines\":null,\"preview\":null}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"contents\":[{\"type\":\"resource\","
                    + "\"fileToken\":\"0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01\","
                    + "\"name\":\"\",\"totalBytes\":null,\"totalLines\":null,\"preview\":null}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"contents\":[{\"type\":\"resource\","
                    + "\"fileToken\":\"0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01\","
                    + "\"name\":5,\"totalBytes\":null,\"totalLines\":null,\"preview\":null}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"contents\":[{\"type\":\"resource\","
                    + "\"fileToken\":\"0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01\","
                    + "\"name\":\"a\",\"totalBytes\":null,\"totalLines\":null,\"preview\":5}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"contents\":[{\"type\":\"resource\","
                    + "\"fileToken\":\"0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01\","
                    + "\"name\":\"a\",\"totalBytes\":null,\"totalLines\":null,\"preview\":null,\"extra\":1}]}"));
    // 遗漏或多余字段
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"contents\":[{\"type\":\"resource\","
                    + "\"fileToken\":\"0fb32eb4-2635-46ed-8e2e-4a4c3f5e1d01\","
                    + "\"name\":\"a\",\"preview\":null}]}"));
  }

  @Test
  void rejectsInvalidRawJsonOnDecode() {
    assertThrows(
        IllegalArgumentException.class,
        () -> decode("{\"role\":\"USER\",\"contents\":[{\"type\":\"json\",\"json\":\"{bad\"}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"contents\":[{\"type\":\"tool_call\",\"toolCallId\":\"c\","
                    + "\"toolName\":\"t\",\"rendererKey\":\"t\",\"argumentsJson\":\"[1]\","
                    + "\"historyAction\":null}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"TOOL\",\"contents\":[{\"type\":\"tool_result\",\"toolCallId\":\"c\","
                    + "\"toolName\":\"t\",\"rendererKey\":\"t\","
                    + "\"contents\":[{\"type\":\"text\",\"text\":\"x\"}],"
                    + "\"error\":false,\"detailsJson\":\"\\\"x\\\"\"}]}"));
  }

  @Test
  void rejectsInvalidRawJsonOnEncode() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            encode(
                new AgentMessage(AgentMessageRole.USER, List.of(new JsonMessageContent("{bad")))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            encode(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT,
                    List.of(new ToolCallMessageContent("c", "t", "t", "[1]")))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            encode(
                new AgentMessage(
                    AgentMessageRole.TOOL,
                    List.of(
                        new ToolResultMessageContent(
                            "c", "t", "t", List.of(new TextMessageContent("x")), false, "5")))));
  }

  @Test
  void rejectsNestedToolCallOrToolResultInToolResultContents() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            encode(
                new AgentMessage(
                    AgentMessageRole.TOOL,
                    List.of(
                        new ToolResultMessageContent(
                            "c",
                            "t",
                            "t",
                            List.of(new ToolCallMessageContent("c2", "t2", "t2", "{}")),
                            false,
                            "{}")))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            encode(
                new AgentMessage(
                    AgentMessageRole.TOOL,
                    List.of(
                        new ToolResultMessageContent(
                            "c",
                            "t",
                            "t",
                            List.of(
                                new ToolResultMessageContent(
                                    "c2",
                                    "t2",
                                    "t2",
                                    List.of(new TextMessageContent("x")),
                                    false,
                                    "{}")),
                            false,
                            "{}")))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"TOOL\",\"contents\":[{\"type\":\"tool_result\",\"toolCallId\":\"c\","
                    + "\"toolName\":\"t\",\"rendererKey\":\"t\","
                    + "\"contents\":[{\"type\":\"tool_call\",\"toolCallId\":\"c2\","
                    + "\"toolName\":\"t2\",\"rendererKey\":\"t2\",\"argumentsJson\":\"{}\","
                    + "\"historyAction\":null}],"
                    + "\"error\":false,\"detailsJson\":\"{}\"}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"TOOL\",\"contents\":[{\"type\":\"tool_result\",\"toolCallId\":\"c\","
                    + "\"toolName\":\"t\",\"rendererKey\":\"t\","
                    + "\"contents\":[{\"type\":\"tool_result\",\"toolCallId\":\"c2\","
                    + "\"toolName\":\"t2\",\"rendererKey\":\"t2\","
                    + "\"contents\":[{\"type\":\"text\",\"text\":\"x\"}],"
                    + "\"error\":false,\"detailsJson\":\"{}\"}],\"error\":false,\"detailsJson\":\"{}\"}]}"));
  }

  @Test
  void rejectsRoleContentMismatchesAndWrongTypedToolResultFields() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"USER\",\"contents\":[{\"type\":\"tool_call\",\"toolCallId\":\"c\","
                    + "\"toolName\":\"t\",\"rendererKey\":\"t\",\"argumentsJson\":\"{}\","
                    + "\"historyAction\":null}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"TOOL\",\"contents\":[{\"type\":\"tool_result\",\"toolCallId\":\"c\","
                    + "\"toolName\":\"t\",\"rendererKey\":\"t\","
                    + "\"contents\":[{\"type\":\"text\",\"text\":\"x\"}],"
                    + "\"error\":\"no\",\"detailsJson\":\"{}\"}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decode(
                "{\"role\":\"TOOL\",\"contents\":[{\"type\":\"tool_result\",\"toolCallId\":\"c\","
                    + "\"toolName\":\"t\",\"rendererKey\":\"t\",\"contents\":{},"
                    + "\"error\":false,\"detailsJson\":\"{}\"}]}"));
  }

  /** json content 是自由 JSON 文本，按原始文本搬运：1e309/1e-324 不得经过 double 归一化。 */
  @Test
  void preservesJsonContentRawNumberTextWithoutDoubleCoercion() {
    AgentMessage message =
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(new JsonMessageContent("{\"big\":1e309,\"tiny\":1e-324}")));

    String encoded = encode(message);

    assertTrue(encoded.contains("1e309"), encoded);
    assertTrue(encoded.contains("1e-324"), encoded);
    assertFalse(encoded.contains("Infinity"), encoded);
    assertEquals(message, decode(encoded));
  }

  /**
   * 测试意图：raw JSON 内容必须是单一严格 JSON 值，缺失文档（空白 / 纯空白）必须在 codec 边界被拒绝；Jackson 3 的 MissingNode 与 Jackson
   * 2 的 null 一样视为缺失，绝不能被当作合法 JSON 值接受。
   */
  @Test
  void rejectsBlankRawJsonDocumentsAtCodecBoundary() {
    for (String raw : List.of("", "   ")) {
      String jsonContent =
          "{\"role\":\"USER\",\"contents\":[{\"type\":\"json\",\"json\":\"" + raw + "\"}]}";
      IllegalArgumentException jsonError =
          assertThrows(IllegalArgumentException.class, () -> decode(jsonContent));
      assertTrue(jsonError.getMessage().contains("content.json"), jsonError.getMessage());

      String toolCall =
          "{\"role\":\"ASSISTANT\",\"contents\":[{\"type\":\"tool_call\","
              + "\"toolCallId\":\"c\",\"toolName\":\"read\",\"rendererKey\":\"read\","
              + "\"argumentsJson\":\""
              + raw
              + "\",\"historyAction\":null}]}";
      IllegalArgumentException argumentsError =
          assertThrows(IllegalArgumentException.class, () -> decode(toolCall));
      assertTrue(
          argumentsError.getMessage().contains("content.argumentsJson"),
          argumentsError.getMessage());
    }
  }
}
