package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.codec.RealtimeEventJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseView;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.web.StrictJacksonConfiguration;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 事件通道帧的严格 JSON 契约：客户端帧精确字段集、canonical UUID；服务端帧确定性编码。 */
class EventFrameCodecTest {

  private static final Long THREAD = 1L;
  private static final UUID CONNECTION_ID = new UUID(0L, 2L);
  private static final ResourceKey THREAD_KEY = new ResourceKey(ResourceKind.THREAD, THREAD);
  private static final ResourceKey THREAD_TREE_KEY =
      new ResourceKey(ResourceKind.THREAD_TREE, THREAD);
  private static final String TREE_CURSOR =
      "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
  private static final String PREVIOUS_TREE_CURSOR =
      "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
  private static final ResourceKey INTERACTIONS_KEY =
      new ResourceKey(ResourceKind.INTERACTIONS, null);
  private static final ResourceKey ENVIRONMENTS_KEY =
      new ResourceKey(ResourceKind.ENVIRONMENTS, null);
  private static final Long CHAT_SPACE = 131354989131639L;
  private static final ResourceKey CHAT_SPACE_KEY =
      new ResourceKey(ResourceKind.CHAT_SPACE, CHAT_SPACE);
  private static final ResourceKey CHAT_SPACE_TREE_KEY =
      new ResourceKey(ResourceKind.CHAT_SPACE_TREE, CHAT_SPACE);
  private static final Long CHAT_GROUP = 150119987579016L;
  private static final ResourceKey CHAT_SPACES_KEY =
      new ResourceKey(ResourceKind.CHAT_SPACES, null);
  private static final EventFrameCodec CODEC = newCodec();
  private static final Long ENVIRONMENT = 56294995342131L;
  private static final UUID DOCUMENT = UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final UUID VIEW = UUID.fromString("55555555-5555-5555-5555-555555555555");
  private static final UUID CLAIM = UUID.fromString("66666666-6666-6666-6666-666666666666");
  private static final String PUBLIC_KEY = "A".repeat(43);

  private static String event(ResourceKey key, Signal signal) {
    return event(key, signal, null);
  }

  private static String event(ResourceKey key, Signal signal, UUID subscriptionId) {
    return new String(
        EventFrameBuffer.encode(Integer.MAX_VALUE, CODEC.event(key, signal, subscriptionId))
            .orElseThrow(),
        StandardCharsets.UTF_8);
  }

  private static EventFrameCodec newCodec() {
    JsonMapper.Builder builder = JsonMapper.builder();
    new StrictJacksonConfiguration().httpJsonCustomizer().customize(builder);
    return new EventFrameCodec(new RealtimeEventJsonCodec(), builder.build());
  }

  @Test
  void threadSnapshotFingerprintHashesExactWireDataDeterministically() throws Exception {
    var mapperBuilder = JsonMapper.builder();
    new StrictJacksonConfiguration().httpJsonCustomizer().customize(mapperBuilder);
    var mapper = mapperBuilder.build();
    var snapshot = new HarnessThreadSnapshotDTO();
    var thread = new HarnessThreadDTO();
    thread.setVersion(7L);
    snapshot.setThread(thread);
    snapshot.setToolInvocations(List.of());
    var signal = new Signal.ThreadSnapshot(snapshot);

    String encoded = event(THREAD_KEY, signal);
    String expected =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(snapshot)));

    assertEquals(expected, CODEC.fingerprint(signal));
    assertEquals(expected, CODEC.fingerprint(new Signal.ThreadSnapshot(snapshot)));
    assertEquals(mapper.valueToTree(snapshot), mapper.readTree(encoded).path("data"));
  }

  @Test
  void chatSpaceResourcesAndChangedFramesUseEmptyData() {
    assertEquals(
        new EventFrameCodec.SubscriptionFrame(
            EventFrameCodec.SubscriptionType.SUBSCRIBE, CHAT_SPACE_KEY),
        CODEC.decode(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-space\",\"id\":\""
                + CHAT_SPACE
                + "\"}}"));
    assertEquals(
        new EventFrameCodec.SubscriptionFrame(
            EventFrameCodec.SubscriptionType.SUBSCRIBE, CHAT_SPACES_KEY),
        CODEC.decode("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-spaces\"}}"));
    assertEquals(
        "{\"type\":\"event\",\"resource\":{\"kind\":\"chat-space\",\"id\":\""
            + CHAT_SPACE
            + "\"},\"name\":\"changed\",\"data\":{}}",
        event(CHAT_SPACE_KEY, new Signal.ChatSpaceChanged()));
    assertEquals(
        "{\"type\":\"event\",\"resource\":{\"kind\":\"chat-spaces\"},\"name\":\"changed\",\"data\":{}}",
        event(
            new ResourceKey(ResourceKind.CHAT_SPACES, CHAT_SPACE), new Signal.ChatSpacesChanged()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-spaces\",\"id\":\""
                    + CHAT_SPACE
                    + "\"}}"));
  }

  @Test
  void directoryDeltaCarriesOnlyItsSubscriptionIdentity() {
    assertEquals(
        new EventFrameCodec.SubscriptionFrame(
            EventFrameCodec.SubscriptionType.SUBSCRIBE, CHAT_SPACE_TREE_KEY, null, DOCUMENT, null),
        CODEC.decode(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-space-tree\",\"id\":\""
                + CHAT_SPACE
                + "\"},\"subscriptionId\":\"44444444-4444-4444-4444-444444444444\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-space-tree\",\"id\":\""
                    + CHAT_SPACE
                    + "\"},\"afterTreeVersion\":\"17\"}"));
    assertEquals(
        "{\"type\":\"event\",\"resource\":{\"kind\":\"chat-space-tree\",\"id\":\""
            + CHAT_SPACE
            + "\"},\"name\":\"delta\",\"subscriptionId\":\"44444444-4444-4444-4444-444444444444\",\"data\":{\"groups\":[],\"sessions\":[],\"removedGroupIds\":[\""
            + CHAT_GROUP
            + "\"],\"removedSessionIds\":[]}}",
        event(
            CHAT_SPACE_TREE_KEY,
            new Signal.ChatSpaceTreeDelta(
                new ChatSpaceTreeEventPublisher.Delta(
                    List.of(), List.of(), List.of(CHAT_GROUP), List.of())),
            DOCUMENT));
  }

  @Test
  void subscriptionWireNamesAreStableInTurkish() throws Exception {
    // 协议名在类初始化时确定，独立 JVM 避免依赖测试顺序或修改共享 Locale。
    Process process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.language=tr",
                "-Duser.country=TR",
                "-cp",
                System.getProperty(
                    "surefire.test.class.path", System.getProperty("java.class.path")),
                TurkishProbe.class.getName())
            .redirectErrorStream(true)
            .start();
    try (var output = process.getInputStream()) {
      assertTrue(process.waitFor(30, TimeUnit.SECONDS));
      assertEquals(
          0, process.exitValue(), new String(output.readAllBytes(), StandardCharsets.UTF_8));
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
      }
    }
  }

  static class TurkishProbe {
    public static void main(String[] args) {
      assertEquals("tr", Locale.getDefault().getLanguage());
      var test = new EventFrameCodecTest();
      test.decodesSubscribeAndUnsubscribeFrames();
      test.encodesThreadAndOpaqueTreeSubscribedCursors();
    }
  }

  @Test
  void decodesSubscribeAndUnsubscribeFrames() {
    assertEquals(
        new EventFrameCodec.SubscriptionFrame(
            EventFrameCodec.SubscriptionType.SUBSCRIBE, THREAD_KEY),
        CODEC.decode(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                + THREAD
                + "\"}}"));
    assertEquals(
        new EventFrameCodec.SubscriptionFrame(
            EventFrameCodec.SubscriptionType.SUBSCRIBE, THREAD_KEY, 7L, null, null),
        CODEC.decode(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                + THREAD
                + "\"},\"afterEntryId\":\"7\"}"));
    assertEquals(
        new EventFrameCodec.SubscriptionFrame(
            EventFrameCodec.SubscriptionType.UNSUBSCRIBE, CHAT_SPACE_KEY),
        CODEC.decode(
            "{\"type\":\"unsubscribe\",\"resource\":{\"kind\":\"chat-space\",\"id\":\""
                + CHAT_SPACE
                + "\"}}"));
    assertEquals(
        new EventFrameCodec.SubscriptionFrame(
            EventFrameCodec.SubscriptionType.SUBSCRIBE, ENVIRONMENTS_KEY),
        CODEC.decode("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"environments\"}}"));
    // 执行树按真实根 id 订阅；交互与 Environment 是无 id 的全局资源。
    assertEquals(
        new EventFrameCodec.SubscriptionFrame(
            EventFrameCodec.SubscriptionType.SUBSCRIBE, THREAD_TREE_KEY),
        CODEC.decode(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));
    assertEquals(
        new EventFrameCodec.RefreshFrame(THREAD_TREE_KEY),
        CODEC.decode(
            "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"}}"));
    assertEquals(
        new EventFrameCodec.RefreshFrame(ENVIRONMENTS_KEY),
        CODEC.decode("{\"type\":\"refresh\",\"resource\":{\"kind\":\"environments\"}}"));
    assertEquals(
        new EventFrameCodec.SubscriptionFrame(
            EventFrameCodec.SubscriptionType.SUBSCRIBE, INTERACTIONS_KEY),
        CODEC.decode("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"interactions\"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode("{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-space\"}}"));
  }

  @Test
  void rejectsFramesWithoutType() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"action\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                    + THREAD
                    + "\"}}"));
  }

  @Test
  void rejectsUnknownRefreshFields() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"refresh\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                    + THREAD
                    + "\"},\"requestId\":\"1\"}"));
  }

  @Test
  void rejectsUnknownVersionField() {
    String base =
        "\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}";
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode("{\"version\":2," + base + "}"));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode("{\"version\":1," + base + "}"));
  }

  @Test
  void fileUploadGrantUsesCreateKeyInsteadOfTrustedCreateRequestHash() {
    UUID createKey = UUID.fromString("00000000-0000-0000-0000-000000000007");
    UUID operationId = UUID.fromString("00000000-0000-0000-0000-000000000008");
    Long environmentId = 9L;
    String prefix =
        "{\"type\":\"file-grant\",\"mode\":\"upload\",\"requestId\":\""
            + DOCUMENT
            + "\",\"chatSpaceId\":\""
            + CHAT_SPACE
            + "\",\"publicKey\":\"key\",\"environmentId\":\""
            + environmentId
            + "\",\"cwd\":\"/repo\",\"operationId\":\""
            + operationId
            + "\"";
    var frame =
        assertInstanceOf(
            EventFrameCodec.FileGrantFrame.class,
            CODEC.decode(prefix + ",\"createKey\":\"" + createKey + "\"}"));
    assertEquals(createKey, frame.createKey());
    assertEquals(operationId, frame.operationId());
    assertNull(frame.sessionId());
    assertNull(frame.threadId());
    Long threadId = 18L;
    var existing =
        assertInstanceOf(
            EventFrameCodec.FileGrantFrame.class,
            CODEC.decode(
                prefix + ",\"sessionId\":\"" + THREAD + "\",\"threadId\":\"" + threadId + "\"}"));
    assertEquals(THREAD, existing.sessionId());
    assertEquals(threadId, existing.threadId());
    assertNull(existing.createKey());
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(prefix + ",\"sessionId\":\"" + THREAD + "\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(prefix + ",\"threadId\":\"" + threadId + "\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                prefix
                    + ",\"createRequestHash\":\""
                    + "12".repeat(32)
                    + "\",\"createKey\":\""
                    + createKey
                    + "\"}"));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(prefix + "}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                prefix + ",\"sessionId\":\"" + THREAD + "\",\"createKey\":\"" + createKey + "\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                prefix
                    + ",\"sessionId\":\""
                    + THREAD
                    + "\",\"threadId\":\""
                    + threadId
                    + "\",\"createKey\":\""
                    + createKey
                    + "\"}"));
  }

  @Test
  void fileReadGrantRequiresBrowserOperationAndReceiptIds() {
    UUID operationId = UUID.fromString("00000000-0000-0000-0000-000000000010");
    Long receiptId = 17L;
    String frame =
        "{\"type\":\"file-grant\",\"mode\":\"read\",\"requestId\":\""
            + DOCUMENT
            + "\",\"chatSpaceId\":\""
            + CHAT_SPACE
            + "\",\"publicKey\":\"key\",\"operationId\":\""
            + operationId
            + "\",\"receiptId\":\""
            + receiptId
            + "\"}";
    var decoded = assertInstanceOf(EventFrameCodec.FileGrantFrame.class, CODEC.decode(frame));
    assertEquals(operationId, decoded.operationId());
    assertEquals(receiptId, decoded.receiptId());
    assertNull(decoded.environmentId());
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(frame.replace(",\"operationId\":\"" + operationId, "")));
  }

  @Test
  void p2pOfferUsesCanonicalIdentityAndKeyAndAnswerHasOneOutcome() {
    String key = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    UUID signal = UUID.fromString("00000000-0000-0000-0000-000000000011");
    UUID daemon = UUID.fromString("00000000-0000-0000-0000-000000000012");
    var offer =
        assertInstanceOf(
            EventFrameCodec.P2pOffer.class,
            CODEC.decode(
                "{\"type\":\"p2p-offer\",\"signalId\":\""
                    + signal
                    + "\",\"environmentId\":\""
                    + ENVIRONMENT
                    + "\",\"daemonInstanceId\":\""
                    + daemon
                    + "\",\"publicKey\":\""
                    + key
                    + "\",\"offer\":\"sdp\"}"));
    assertEquals(signal, offer.signalId());
    assertEquals(daemon, offer.daemonInstanceId());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"p2p-offer\",\"signalId\":\""
                    + signal
                    + "\",\"environmentId\":\""
                    + ENVIRONMENT
                    + "\",\"daemonInstanceId\":\""
                    + daemon
                    + "\",\"publicKey\":\"key\",\"offer\":\"sdp\"}"));
    assertEquals(
        "{\"type\":\"p2p-answer\",\"signalId\":\"" + signal + "\",\"answer\":\"answer-sdp\"}",
        CODEC.p2pAnswer(signal, "answer-sdp", null));
    assertEquals(
        "{\"type\":\"p2p-answer\",\"signalId\":\"" + signal + "\",\"failure\":\"UNAUTHORIZED\"}",
        CODEC.p2pAnswer(signal, null, "UNAUTHORIZED"));
    assertThrows(IllegalArgumentException.class, () -> CODEC.p2pAnswer(signal, null, null));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.p2pAnswer(signal, "answer", "failure"));
  }

  @Test
  void directoryAckDoesNotCarryACursor() {
    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"chat-space-tree\",\"id\":\""
            + CHAT_SPACE
            + "\"},\"subscriptionId\":\"44444444-4444-4444-4444-444444444444\"}",
        CODEC.directorySubscribed(CHAT_SPACE_TREE_KEY, DOCUMENT));
  }

  @Test
  void rejectsNonCanonicalTypeCase() {
    String resource = "{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}";
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode("{\"type\":\"SUBSCRIBE\",\"resource\":" + resource + "}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode("{\"type\":\"Subscribe\",\"resource\":" + resource + "}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"UNSUBSCRIBE\",\"resource\":{\"kind\":\"chat-space\",\"id\":\""
                    + CHAT_SPACE
                    + "\"}}"));
  }

  @Test
  void acceptsOnlyCanonicalNonNullThreadAfterEntryId() {
    String resource = "{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}";
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"subscribe\",\"resource\":" + resource + ",\"afterEntryId\":null}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"subscribe\",\"resource\":"
                    + resource
                    + ",\"afterEntryId\":\"not-a-uuid\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"chat-space\",\"id\":\""
                    + CHAT_SPACE
                    + "\"},\"afterEntryId\":\"7\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode("{\"type\":\"subscribe\",\"resource\":" + resource + ",\"extra\":\"x\"}"));
  }

  @Test
  void rejectsMalformedResources() {
    String prefix = "{\"type\":\"subscribe\",\"resource\":";
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(prefix + "{\"kind\":\"agent\",\"id\":\"" + THREAD + "\"}}"));
    IllegalArgumentException invalidId =
        assertThrows(
            IllegalArgumentException.class,
            () -> CODEC.decode(prefix + "{\"kind\":\"thread\",\"id\":\"not-a-uuid\"}}"));
    assertEquals(
        "frame.resource.id must be a canonical positive decimal string", invalidId.getMessage());
    assertNull(invalidId.getCause());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                prefix + "{\"kind\":\"thread\",\"id\":\"00000000-0000-0000-0000-ABCDEF012345\"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(prefix + "{\"kind\":\"thread\",\"id\":\"{" + THREAD + "}\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                prefix + "{\"kind\":\"thread\",\"id\":\"" + THREAD + "\",\"extra\":true}}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(prefix + "{\"kind\":\"environments\",\"id\":\"" + THREAD + "\"}}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode(prefix + "{\"kind\":\"interactions\",\"id\":\"" + THREAD + "\"}}"));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode(prefix + "{\"kind\":\"thread-tree\"}}"));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.decode(prefix + "{\"kind\":\"thread\"}}"));
    assertThrows(IllegalArgumentException.class, () -> CODEC.decode(prefix + "\"nope\"}"));
  }

  @Test
  void rejectsUnknownTypeAndMalformedJson() {
    String resource = "{\"kind\":\"thread\",\"id\":\"" + THREAD + "\"}";
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode("{\"type\":\"ping\",\"resource\":" + resource + "}"));
    IllegalArgumentException invalidJson =
        assertThrows(IllegalArgumentException.class, () -> CODEC.decode("{not json"));
    assertEquals("malformed client frame JSON", invalidJson.getMessage());
    assertNull(invalidJson.getCause());
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.decode("{\"type\":\"subscribe\",\"resource\":" + resource + "} trailing"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":\""
                    + THREAD
                    + "\",\"id\":\""
                    + THREAD
                    + "\"}}"));
  }

  @Test
  void encodesThreadAndOpaqueTreeSubscribedCursors() {
    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"},\"cursor\":\"0\"}",
        CODEC.subscribed(THREAD_KEY, 7L));
    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"environments\"},\"cursor\":\"0\"}",
        CODEC.subscribed(ENVIRONMENTS_KEY, 0L));
    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
            + THREAD
            + "\"},\"cursor\":\""
            + TREE_CURSOR
            + "\"}",
        CODEC.subscribed(THREAD_TREE_KEY, TREE_CURSOR));
    assertEquals(
        "{\"type\":\"subscribed\",\"resource\":{\"kind\":\"interactions\"},\"cursor\":\"0\"}",
        CODEC.subscribed(INTERACTIONS_KEY, 0L));
    assertThrows(IllegalArgumentException.class, () -> CODEC.subscribed(THREAD_KEY, -1L));
    assertThrows(IllegalArgumentException.class, () -> CODEC.subscribed(ENVIRONMENTS_KEY, 1L));
    assertThrows(IllegalArgumentException.class, () -> CODEC.subscribed(THREAD_TREE_KEY, 1L));
    assertThrows(IllegalArgumentException.class, () -> CODEC.subscribed(INTERACTIONS_KEY, 1L));
  }

  @Test
  void encodesEventFramesWithUnifiedNameAndDataShape() {
    HarnessThreadSnapshotDTO threadSnapshot = new HarnessThreadSnapshotDTO();
    String threadEvent = event(THREAD_KEY, new Signal.ThreadSnapshot(threadSnapshot));
    assertTrue(threadEvent.contains("\"name\":\"snapshot\""));
    assertTrue(threadEvent.contains("\"data\":{"));
    assertTrue(threadEvent.contains("\"entries\""));
    assertFalse(threadEvent.contains("\"cursor\""));

    RealtimeEvent.ModelDelta delta =
        new RealtimeEvent.ModelDelta(
            THREAD,
            9L,
            1,
            1L,
            new ProviderStreamEvent.TextDelta("hi"),
            Instant.parse("2026-08-05T00:00:00Z"));
    assertEquals(
        "{\"type\":\"event\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"},\"name\":\"realtime\",\"data\":"
            + new RealtimeEventJsonCodec().encode(delta)
            + "}",
        event(THREAD_KEY, new Signal.Realtime(delta)));

    // 提示型资源：Environment 的 data 为空对象，交互携带真实执行根；执行树只发送快照。
    assertEquals(
        "{\"type\":\"event\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
            + THREAD
            + "\"},\"name\":\"snapshot\",\"cursor\":\""
            + TREE_CURSOR
            + "\",\"data\":{\"nodes\":[]}}",
        event(THREAD_TREE_KEY, new Signal.ThreadTreeSnapshot(TREE_CURSOR, List.of())));
    assertEquals(
        "{\"type\":\"event\",\"resource\":{\"kind\":\"environments\"},\"name\":\"changed\",\"data\":{}}",
        event(ENVIRONMENTS_KEY, new Signal.EnvironmentChanged()));
    assertEquals(
        "{\"type\":\"event\",\"resource\":{\"kind\":\"interactions\"},\"name\":\"changed\",\"data\":{\"rootThreadId\":\""
            + THREAD
            + "\"}}",
        event(INTERACTIONS_KEY, new Signal.InteractionsChanged(THREAD)));
  }

  @Test
  void treeCursorSubscribeAndDeltaWireUseOpaqueCursors() {
    assertEquals(
        new EventFrameCodec.SubscriptionFrame(
            EventFrameCodec.SubscriptionType.SUBSCRIBE, THREAD_TREE_KEY, null, null, TREE_CURSOR),
        CODEC.decode(
            "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                + THREAD
                + "\"},\"afterTreeCursor\":\""
                + TREE_CURSOR
                + "\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
                    + THREAD
                    + "\"},\"afterTreeCursor\":\""
                    + TREE_CURSOR.toUpperCase()
                    + "\"}"));
    assertEquals(
        "{\"type\":\"event\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
            + THREAD
            + "\"},\"name\":\"delta\",\"cursor\":\""
            + TREE_CURSOR
            + "\",\"data\":{\"fromCursor\":\""
            + PREVIOUS_TREE_CURSOR
            + "\",\"nodes\":[],\"removedThreadIds\":[\"old-node\"]}}",
        event(
            THREAD_TREE_KEY,
            new Signal.ThreadTreeDelta(
                new ThreadTreeEventPublisher.Delta(
                    TREE_CURSOR, PREVIOUS_TREE_CURSOR, List.of(), List.of("old-node")))));
  }

  @Test
  void encodesAuthoritativeTreeSnapshotWithOpaqueCursor() {
    HarnessThreadTreeNodeDTO treeNode = new HarnessThreadTreeNodeDTO();
    treeNode.setThreadId("1");
    treeNode.setName("root");
    treeNode.setUpdatedAt(Instant.parse("2026-08-05T00:00:00Z"));

    var frame =
        JsonMapper.builder()
            .build()
            .readTree(
                event(
                    THREAD_TREE_KEY,
                    new Signal.ThreadTreeSnapshot(TREE_CURSOR, List.of(treeNode))));

    assertEquals("event", frame.path("type").asText());
    assertEquals("thread-tree", frame.path("resource").path("kind").asText());
    assertEquals("snapshot", frame.path("name").asText());
    assertEquals(1, frame.path("data").path("nodes").size());
    assertEquals("root", frame.path("data").path("nodes").get(0).path("name").asText());
    assertTrue(frame.path("data").path("nodes").get(0).path("updatedAt").isNumber());
    assertEquals(TREE_CURSOR, frame.path("cursor").asText());
  }

  @Test
  void treeSnapshotAndHintSignalsRequireTheirOwnResourceKind() {
    assertThrows(
        IllegalArgumentException.class,
        () -> event(ENVIRONMENTS_KEY, new Signal.ThreadTreeSnapshot(TREE_CURSOR, List.of())));
    assertThrows(
        IllegalArgumentException.class,
        () -> event(THREAD_TREE_KEY, new Signal.EnvironmentChanged()));
    assertThrows(
        IllegalArgumentException.class,
        () -> event(THREAD_TREE_KEY, new Signal.InteractionsChanged(THREAD)));
    assertThrows(
        IllegalArgumentException.class,
        () -> event(INTERACTIONS_KEY, new Signal.ThreadTreeSnapshot(TREE_CURSOR, List.of())));
  }

  /**
   * 测试意图：单帧超限的 Thread 快照按其真实 DTO version 编为顶层 {@code version}（与 {@code resource} 同级、canonical
   * 十进制字符串），执行树不带 version；两者都不带 name/data，也不允许其他资源或缺少权威 version。
   */
  @Test
  void encodesSnapshotRefWithTopLevelVersionOnlyForThreads() {
    String fingerprint = "a".repeat(64);
    assertThrows(IllegalArgumentException.class, () -> CODEC.snapshotRef(THREAD_KEY, 1L, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> CODEC.snapshotRef(THREAD_TREE_KEY, null, fingerprint));
    assertEquals(
        "{\"type\":\"snapshot-ref\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"},\"version\":\"9223372036854775807\",\"fingerprint\":\""
            + fingerprint
            + "\"}",
        CODEC.snapshotRef(THREAD_KEY, Long.MAX_VALUE, fingerprint));
    assertEquals(
        "{\"type\":\"snapshot-ref\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"},\"version\":\"0\",\"fingerprint\":\""
            + fingerprint
            + "\"}",
        CODEC.snapshotRef(THREAD_KEY, 0L, fingerprint));
    assertEquals(
        "{\"type\":\"snapshot-ref\",\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
            + THREAD
            + "\"}}",
        CODEC.snapshotRef(THREAD_TREE_KEY, null, null));

    // 缺少权威 version 或类型不符都不允许回退到合成值。
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.snapshotRef(THREAD_KEY, null, fingerprint));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.snapshotRef(THREAD_KEY, -1L, fingerprint));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.snapshotRef(THREAD_TREE_KEY, 1L, null));
    assertThrows(IllegalArgumentException.class, () -> CODEC.snapshotRef(CHAT_SPACE_KEY, 1L, null));
    assertThrows(
        IllegalArgumentException.class, () -> CODEC.snapshotRef(ENVIRONMENTS_KEY, null, null));
  }

  @Test
  void encodesResyncHeartbeatAndErrorFrames() {
    assertEquals(
        "{\"type\":\"resync\",\"resource\":{\"kind\":\"chat-space\",\"id\":\""
            + CHAT_SPACE
            + "\"}}",
        CODEC.resync(CHAT_SPACE_KEY));
    assertEquals("{\"type\":\"heartbeat\"}", CODEC.heartbeat());
    assertEquals(
        "{\"type\":\"error\",\"code\":\"INVALID_FRAME\",\"message\":\"boom\"}",
        CODEC.error(EventFrameCodec.INVALID_FRAME, "boom"));
    assertEquals(
        "{\"type\":\"error\",\"code\":\"RESOURCE_NOT_FOUND\",\"message\":\"missing\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"}}",
        CODEC.error(EventFrameCodec.RESOURCE_NOT_FOUND, "missing", THREAD_KEY));
  }

  @Test
  void encodesConnectedAndIdeUseAcceptedFrames() {
    assertEquals(
        "{\"type\":\"connected\",\"eventNodeId\":\""
            + DOCUMENT
            + "\",\"connectionId\":\""
            + CONNECTION_ID
            + "\",\"heartbeatIntervalMillis\":\"20000\"}",
        CODEC.connected(DOCUMENT, CONNECTION_ID, 20_000L));
    // heartbeat 间隔声明的是服务端实际配置，非正数直接拒绝，防止客户端推导出无效失联预算。
    assertThrows(IllegalArgumentException.class, () -> CODEC.connected(DOCUMENT, CONNECTION_ID, 0));
    assertEquals(
        "{\"type\":\"ide-use-accepted\",\"revision\":\"9223372036854775807\",\"intents\":[]}",
        CODEC.ideUseAccepted(Long.MAX_VALUE, List.of()));
    assertThrows(IllegalArgumentException.class, () -> CODEC.ideUseAccepted(0, List.of()));
  }

  @Test
  void decodesPendingAndBoundViewsWithCanonicalValues() {
    String json =
        """
        {"type":"ide-use","browserSessionId":"%s","revision":"3","publicKey":"%s","views":[
          {"environmentId":"%s","viewId":"%s","claimId":"%s","action":"create","directory":" /exact path "},
          {"environmentId":"%s","viewId":"%s","claimId":"%s","bindingEpoch":"9223372036854775807"}
        ]}
        """
            .formatted(
                DOCUMENT,
                PUBLIC_KEY,
                ENVIRONMENT,
                VIEW,
                CLAIM,
                ENVIRONMENT,
                DOCUMENT,
                CONNECTION_ID);
    EventFrameCodec.IdeUseFrame frame = (EventFrameCodec.IdeUseFrame) CODEC.decode(json);
    assertEquals(
        new IdeBrowserUse(
            DOCUMENT,
            3,
            List.of(
                new IdeBrowserUseView(
                    EnvironmentId.of(ENVIRONMENT), DOCUMENT, CONNECTION_ID, Long.MAX_VALUE),
                new IdeBrowserUseView(
                    EnvironmentId.of(ENVIRONMENT),
                    VIEW,
                    CLAIM,
                    null,
                    new IdeOpenIntent.Create(" /exact path "))),
            PUBLIC_KEY),
        frame.use());
    assertNull(
        frame.use().loginSessionId(), "authentication is attached by the connection, not wire");
  }

  /** 每个 action 只接受自己的字段，epoch 不能经 JSON 数字或 null 强制转换。 */
  @Test
  void decodesOnlyExactCreateResumeAndRecoverShape() {
    String expected =
        "\"expectedDaemonInstanceId\":\""
            + DOCUMENT
            + "\",\"expectedBindingEpoch\":\""
            + Long.MAX_VALUE
            + "\"";
    String original =
        "\"originalClaimId\":\""
            + CLAIM
            + "\",\"originalEventNodeId\":\""
            + DOCUMENT
            + "\",\"originalConnectionId\":\""
            + CONNECTION_ID
            + "\"";
    String resume = ",\"action\":\"resume\",";
    String recover = ",\"action\":\"recover\"," + original;
    assertEquals(
        new IdeOpenIntent.Resume(DOCUMENT, Long.MAX_VALUE), decodeOpenIntent(resume + expected));
    var originalConnection = new ConnectionIdentity(DOCUMENT, CONNECTION_ID);
    assertEquals(
        new IdeOpenIntent.Recover(CLAIM, originalConnection, null, null),
        decodeOpenIntent(recover));
    assertEquals(
        new IdeOpenIntent.Recover(CLAIM, originalConnection, DOCUMENT, null),
        decodeOpenIntent(recover + ",\"expectedDaemonInstanceId\":\"" + DOCUMENT + "\""));
    assertEquals(
        new IdeOpenIntent.Recover(CLAIM, originalConnection, DOCUMENT, Long.MAX_VALUE),
        decodeOpenIntent(recover + "," + expected));
    assertEquals(
        new IdeOpenIntent.Create(null),
        decodeOpenIntent(",\"action\":\"create\",\"directory\":null"));
    for (String invalid :
        List.of(
            "",
            ",\"action\":\"CREATE\"",
            ",\"action\":\"create\"," + expected,
            ",\"action\":\"create\",\"bindingEpoch\":\"1\"",
            ",\"action\":\"create\",\"directory\":42",
            ",\"action\":\"create\",\"directory\":\"" + "a".repeat(4097) + "\"",
            ",\"action\":\"create\",\"directory\":\"invalid\\u0000\"",
            ",\"bindingEpoch\":null",
            ",\"action\":\"resume\"",
            resume + expected.replace("\"" + Long.MAX_VALUE + "\"", "9"),
            resume + expected.replace("\"" + Long.MAX_VALUE + "\"", "\"01\""),
            resume + expected + ",\"directory\":null",
            recover + ",\"expectedBindingEpoch\":\"1\"",
            recover + ",\"expectedDaemonInstanceId\":null",
            recover + ",\"expectedBindingEpoch\":null",
            recover
                + ",\"expectedDaemonInstanceId\":\""
                + DOCUMENT
                + "\",\"expectedBindingEpoch\":null",
            recover + ",\"expectedDaemonInstanceId\":null,\"expectedBindingEpoch\":\"1\"",
            recover + ",\"expectedDaemonInstanceId\":null,\"expectedBindingEpoch\":null",
            ",\"action\":\"recover\",\"originalClaimId\":\"" + CLAIM + "\"")) {
      assertThrows(
          IllegalArgumentException.class, () -> CODEC.decode(ideUseWithView(invalid)), invalid);
    }
  }

  private static IdeOpenIntent decodeOpenIntent(String extraFields) {
    return ((EventFrameCodec.IdeUseFrame) CODEC.decode(ideUseWithView(extraFields)))
        .use()
        .views()
        .getFirst()
        .openIntent();
  }

  private static String ideUseWithView(String extraFields) {
    return """
        {"type":"ide-use","browserSessionId":"%s","revision":"1","publicKey":"%s","views":[
          {"environmentId":"%s","viewId":"%s","claimId":"%s"%s}]}
        """
        .formatted(DOCUMENT, PUBLIC_KEY, ENVIRONMENT, VIEW, CLAIM, extraFields);
  }

  @Test
  void rejectsMalformedIdeUseFrames() {
    String validViews =
        "[{\"environmentId\":\""
            + ENVIRONMENT
            + "\",\"viewId\":\""
            + VIEW
            + "\",\"claimId\":\""
            + CLAIM
            + "\",\"action\":\"create\"}]";
    String prefix =
        "{\"type\":\"ide-use\",\"browserSessionId\":\"" + DOCUMENT + "\",\"revision\":\"";
    String suffix = "\",\"views\":" + validViews + "}";
    for (String revision : List.of("0", "01", "-1", "9223372036854775808", "1.0")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> CODEC.decode(prefix + revision + suffix),
          "revision must be canonical positive long: " + revision);
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"ide-use\",\"browserSessionId\":\""
                    + DOCUMENT
                    + "\",\"revision\":1,\"views\":"
                    + validViews
                    + "}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"ide-use\",\"browserSessionId\":\""
                    + DOCUMENT
                    + "\",\"revision\":\"1\"}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"ide-use\",\"browserSessionId\":\""
                    + DOCUMENT
                    + "\",\"revision\":\"1\",\"views\":[{\"environmentId\":\""
                    + ENVIRONMENT
                    + "\",\"viewId\":\""
                    + VIEW
                    + "\",\"claimId\":\""
                    + CLAIM
                    + "\",\"bindingEpoch\":\"0\"}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"ide-use\",\"browserSessionId\":\""
                    + DOCUMENT
                    + "\",\"revision\":\"1\",\"views\":[{\"environmentId\":\""
                    + ENVIRONMENT
                    + "\",\"viewId\":\""
                    + VIEW
                    + "\",\"claimId\":\""
                    + CLAIM
                    + "\",\"extra\":true}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"ide-use\",\"browserSessionId\":\""
                    + DOCUMENT
                    + "\",\"revision\":\"1\",\"views\":[{\"environmentId\":\""
                    + ENVIRONMENT
                    + "\",\"viewId\":\""
                    + VIEW
                    + "\",\"claimId\":\""
                    + CLAIM
                    + "\",\"action\":\"create\"},{\"environmentId\":\""
                    + ENVIRONMENT
                    + "\",\"viewId\":\""
                    + VIEW
                    + "\",\"claimId\":\""
                    + CLAIM
                    + "\",\"action\":\"create\"}]}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CODEC.decode(
                "{\"type\":\"ide-use\",\"browserSessionId\":\""
                    + DOCUMENT
                    + "\",\"revision\":\"1\",\"views\":"
                    + oversizedViews()
                    + "}"));
  }

  @Test
  void rejectsMalformedIdeUsePublicKeys() {
    for (String publicKey : List.of("short", "A".repeat(42), "A".repeat(44))) {
      String json =
          "{\"type\":\"ide-use\",\"browserSessionId\":\""
              + DOCUMENT
              + "\",\"revision\":\"1\",\"publicKey\":\""
              + publicKey
              + "\",\"views\":[]}";
      assertThrows(IllegalArgumentException.class, () -> CODEC.decode(json));
    }
  }

  @Test
  void ideUseValidationDoesNotEchoRejectedInput() {
    String invalidEnvironment = "not-a-uuid-" + "x".repeat(1024);
    IllegalArgumentException viewError =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CODEC.decode(
                    "{\"type\":\"ide-use\",\"browserSessionId\":\""
                        + DOCUMENT
                        + "\",\"revision\":\"1\",\"publicKey\":\""
                        + PUBLIC_KEY
                        + "\",\"views\":[{\"environmentId\":\""
                        + invalidEnvironment
                        + "\",\"viewId\":\""
                        + VIEW
                        + "\",\"claimId\":\""
                        + CLAIM
                        + "\",\"action\":\"create\"}]}"));
    assertEquals("frame.views[] is invalid", viewError.getMessage());

    String invalidDocument = "not-a-uuid-" + "y".repeat(1024);
    IllegalArgumentException documentError =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CODEC.decode(
                    "{\"type\":\"ide-use\",\"browserSessionId\":\""
                        + invalidDocument
                        + "\",\"revision\":\"1\",\"publicKey\":\""
                        + PUBLIC_KEY
                        + "\",\"views\":[]}"));
    assertEquals("frame ide-use is invalid", documentError.getMessage());
  }

  @Test
  void snapshotFailureUsesResourceLevelErrorFrame() {
    assertEquals(
        "{\"type\":\"error\",\"code\":\"TREE_SNAPSHOT_FAILED\",\"message\":\"failed\","
            + "\"resource\":{\"kind\":\"thread-tree\",\"id\":\""
            + THREAD
            + "\"}}",
        CODEC.error(EventFrameCodec.TREE_SNAPSHOT_FAILED, "failed", THREAD_TREE_KEY));
  }

  @Test
  void resyncSignalIsNotAnEventFrame() {
    assertThrows(IllegalArgumentException.class, () -> event(THREAD_KEY, new Signal.Resync()));
  }

  private static String oversizedViews() {
    List<String> views = new ArrayList<>();
    for (int i = 0; i < IdeBrowserUse.MAX_VIEWS + 1; i++) {
      views.add(
          "{\"environmentId\":\""
              + ENVIRONMENT
              + "\",\"viewId\":\""
              + new UUID(0L, i + 1)
              + "\",\"claimId\":\""
              + CLAIM
              + "\"}");
    }
    return "[" + String.join(",", views) + "]";
  }

  /**
   * realtime 帧对 ToolPartial 只做原样透传：data 就是 runtime codec 的 canonical Tool partial JSON，eventId 不丢失。
   */
  @Test
  void passesThroughCanonicalToolPartialData() {
    RealtimeEvent.ToolPartial partial =
        new RealtimeEvent.ToolPartial(
            THREAD,
            7L,
            1,
            new UUID(0L, 9L),
            new ToolResult("call-1", List.of(new TextResultContent("partial")), false, "{}"),
            Instant.parse("2026-08-05T00:00:00Z"));
    String data = new RealtimeEventJsonCodec().encode(partial);

    assertEquals(
        "{\"type\":\"event\",\"resource\":{\"kind\":\"thread\",\"id\":\""
            + THREAD
            + "\"},\"name\":\"realtime\",\"data\":"
            + data
            + "}",
        event(THREAD_KEY, new Signal.Realtime(partial)));
  }
}
