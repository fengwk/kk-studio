package fun.fengwk.kkstudio.web.events;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.codec.RealtimeEventJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry.IntentRevision;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseView;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 事件通道帧的严格 JSON codec：客户端帧手工字段校验（duplicate/trailing/unknown/missing/wrong-type 全部拒绝），服务端帧确定性编码。
 *
 * <p>客户端 subscribe 可为 Thread 提供 {@code afterEntryId}，为 thread-tree 提供 {@code afterTreeCursor}。
 * ChatSpace tree subscribe 必带本地订阅身份 {@code subscriptionId}，目录帧不带游标。 refresh 只允许已订阅的 thread 或
 * thread-tree 资源。所有帧字段集精确。
 *
 * <p>Thread-tree snapshot event 使用顶层 opaque cursor 且 data 为 {@code {nodes:[...]}}；delta event 使用顶层
 * cursor 且 data 为 {@code {fromCursor,nodes,removedThreadIds}}。cursor 是完整 actor-visible DTO 列表的规范化
 * JSON 经 SHA-256 的 lowercase hex。ChatSpace tree 的事件原样回传订阅身份。
 *
 * <p>{@code snapshot-ref} 表示该资源的权威快照本身超出单帧预算，正文不在 wire 上，客户端必须回读 HTTP 事实。Thread 必带顶层 {@code
 * version} 和 {@code fingerprint}（投影 JSON 的 SHA-256），执行树保持现有不带 version 的 snapshot-ref 形式；两者都不带
 * {@code name}/{@code data}。
 */
final class EventFrameCodec {

  static final String INVALID_FRAME = "INVALID_FRAME";
  static final String RESOURCE_NOT_FOUND = "RESOURCE_NOT_FOUND";
  static final String BACKPRESSURE = "BACKPRESSURE";
  static final String SEND_FAILED = "SEND_FAILED";
  static final String IDE_USE_REJECTED = "IDE_USE_REJECTED";
  static final String INVALID_REFRESH_RESOURCE = "INVALID_REFRESH_RESOURCE";
  static final String RESOURCE_NOT_SUBSCRIBED = "RESOURCE_NOT_SUBSCRIBED";
  static final String TREE_SNAPSHOT_FAILED = "TREE_SNAPSHOT_FAILED";
  static final String THREAD_SNAPSHOT_FAILED = "THREAD_SNAPSHOT_FAILED";

  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private static final Set<String> SUBSCRIPTION_FIELDS = orderedSet("type", "resource");
  private static final Set<String> REFRESH_FIELDS = orderedSet("type", "resource");
  private static final Set<String> IDE_USE_FIELDS =
      orderedSet("type", "browserSessionId", "revision", "publicKey", "views");
  private static final Set<String> IDE_USE_VIEW_REQUIRED_FIELDS =
      orderedSet("environmentId", "viewId", "claimId");
  private static final Set<String> IDE_USE_BOUND_VIEW_FIELDS =
      orderedSet("environmentId", "viewId", "claimId", "bindingEpoch");
  private static final Set<String> RESOURCE_FIELDS = orderedSet("kind", "id");
  private static final Set<String> GLOBAL_RESOURCE_FIELDS = orderedSet("kind");

  private static final String THREAD = "thread";
  private static final String ACTOR_THREADS = "actor-threads";
  private static final String THREAD_TREE = "thread-tree";
  private static final String CHAT_SPACE = "chat-space";
  private static final String CHAT_SPACE_TREE = "chat-space-tree";
  private static final String WORKBENCH_TABS = "workbench-tabs";
  private static final String ASSETS = "assets";
  private static final String SCHEDULES = "schedules";
  private static final String CHAT_SPACES = "chat-spaces";
  private static final String INTERACTIONS = "interactions";
  private static final String ENVIRONMENTS = "environments";

  private final RealtimeEventJsonCodec realtimeCodec;
  // Snapshot DTOs have the same wire types on HTTP and WebSocket, including decimal bigint strings.
  private final ObjectMapper snapshotMapper;

  EventFrameCodec(RealtimeEventJsonCodec realtimeCodec, ObjectMapper snapshotMapper) {
    this.realtimeCodec = Objects.requireNonNull(realtimeCodec, "realtimeCodec");
    this.snapshotMapper = Objects.requireNonNull(snapshotMapper, "snapshotMapper");
  }

  /** 客户端帧：资源订阅、执行树 refresh 或完整 IDE 使用列表。 */
  sealed interface ClientFrame
      permits SubscriptionFrame, RefreshFrame, IdeUseFrame, FileGrantFrame, P2pOffer {}

  enum SubscriptionType {
    SUBSCRIBE,
    UNSUBSCRIBE
  }

  record SubscriptionFrame(
      SubscriptionType type,
      ResourceKey resource,
      Long afterEntryId,
      UUID subscriptionId,
      String afterTreeCursor)
      implements ClientFrame {
    SubscriptionFrame(SubscriptionType type, ResourceKey resource) {
      this(type, resource, null, null, null);
    }
  }

  record RefreshFrame(ResourceKey resource) implements ClientFrame {}

  record IdeUseFrame(IdeBrowserUse use) implements ClientFrame {}

  record FileGrantFrame(
      UUID requestId,
      Long chatSpaceId,
      String publicKey,
      Long environmentId,
      UUID operationId,
      String cwd,
      Long sessionId,
      Long threadId,
      UUID createKey,
      Long receiptId)
      implements ClientFrame {}

  record P2pOffer(
      UUID signalId, Long environmentId, UUID daemonInstanceId, String publicKey, String offer)
      implements ClientFrame {}

  String p2pAnswer(UUID signalId, String answer, String failure) {
    Objects.requireNonNull(signalId, "signalId");
    if ((answer == null) == (failure == null)) {
      throw new IllegalArgumentException("Exactly one P2P answer outcome is required");
    }
    ObjectNode node = NODES.objectNode();
    node.put("type", "p2p-answer");
    node.put("signalId", signalId.toString());
    if (failure == null) {
      node.put("answer", answer);
    } else {
      node.put("failure", failure);
    }
    return write(node);
  }

  String fileGrantResult(
      UUID requestId,
      Long environmentId,
      String daemonInstanceId,
      String daemonPublicKey,
      List<String> stunUrls,
      String failure) {
    ObjectNode node = NODES.objectNode();
    node.put("type", "file-grant-result");
    node.put("requestId", requestId.toString());
    if (environmentId != null) {
      ObjectNode grant = node.putObject("grant");
      grant.put("environmentId", environmentId.toString());
      grant.put("daemonInstanceId", daemonInstanceId);
      grant.put("daemonPublicKey", daemonPublicKey);
      if (stunUrls == null || stunUrls.isEmpty()) {
        grant.putNull("p2p");
      } else {
        grant.putObject("p2p").set("stunUrls", MAPPER.valueToTree(stunUrls));
      }
    } else {
      node.put("status", failure);
    }
    return write(node);
  }

  /** 解析客户端帧；非法 JSON 或字段抛 {@link IllegalArgumentException}。 */
  ClientFrame decode(String json) {
    Objects.requireNonNull(json, "json");
    JsonNode root;
    try {
      root = MAPPER.readTree(json);
    } catch (JacksonException error) {
      throw new IllegalArgumentException("malformed client frame JSON");
    }
    ObjectNode node = JsonCodecSupport.object(root, "frame");
    String typeName = JsonCodecSupport.requiredText(node, "type", "frame");
    return switch (typeName) {
      case "subscribe" -> {
        JsonNode resourceNode = node.get("resource");
        boolean thread =
            resourceNode != null
                && resourceNode.isObject()
                && resourceNode.has("kind")
                && resourceNode.get("kind").isString()
                && THREAD.equals(resourceNode.get("kind").stringValue());
        boolean chatSpaceTree =
            resourceNode != null
                && resourceNode.isObject()
                && resourceNode.has("kind")
                && resourceNode.get("kind").isString()
                && CHAT_SPACE_TREE.equals(resourceNode.get("kind").stringValue());
        boolean threadTree =
            resourceNode != null
                && resourceNode.isObject()
                && resourceNode.has("kind")
                && resourceNode.get("kind").isString()
                && THREAD_TREE.equals(resourceNode.get("kind").stringValue());
        JsonCodecSupport.requireFields(
            node,
            SUBSCRIPTION_FIELDS,
            thread
                ? Set.of("afterEntryId")
                : chatSpaceTree
                    ? Set.of("subscriptionId")
                    : threadTree ? Set.of("afterTreeCursor") : Set.of(),
            "frame");
        ResourceKey resource = parseResource(resourceNode);
        Long afterEntryId = node.has("afterEntryId") ? relayId(node, "afterEntryId") : null;
        UUID subscriptionId = chatSpaceTree ? relayUuid(node, "subscriptionId") : null;
        String afterTreeCursor =
            node.has("afterTreeCursor")
                ? canonicalTreeCursor(
                    JsonCodecSupport.requiredText(node, "afterTreeCursor", "frame"),
                    "frame.afterTreeCursor")
                : null;
        yield new SubscriptionFrame(
            SubscriptionType.SUBSCRIBE, resource, afterEntryId, subscriptionId, afterTreeCursor);
      }
      case "unsubscribe" -> {
        JsonCodecSupport.requireFields(node, SUBSCRIPTION_FIELDS, "frame");
        yield new SubscriptionFrame(
            SubscriptionType.UNSUBSCRIBE, parseResource(node.get("resource")));
      }
      case "refresh" -> {
        JsonCodecSupport.requireFields(node, REFRESH_FIELDS, "frame");
        yield new RefreshFrame(parseResource(node.get("resource")));
      }
      case "ide-use" -> {
        JsonCodecSupport.requireFields(node, IDE_USE_FIELDS, "frame");
        yield new IdeUseFrame(parseIdeUse(node));
      }
      case "file-grant" -> parseFileGrant(node);
      case "p2p-offer" -> parseP2pOffer(node);
      default -> throw new IllegalArgumentException("Unknown client frame type");
    };
  }

  private static P2pOffer parseP2pOffer(ObjectNode node) {
    JsonCodecSupport.requireFields(
        node,
        Set.of("type", "signalId", "environmentId", "daemonInstanceId", "publicKey", "offer"),
        "frame");
    UUID signalId = relayUuid(node, "signalId");
    Long environmentId = relayId(node, "environmentId");
    UUID daemonInstanceId = relayUuid(node, "daemonInstanceId");
    String publicKey = JsonCodecSupport.requiredText(node, "publicKey", "frame");
    String offer = JsonCodecSupport.requiredText(node, "offer", "frame");
    try {
      byte[] key = Base64.getUrlDecoder().decode(publicKey);
      if (key.length != 32
          || !Base64.getUrlEncoder().withoutPadding().encodeToString(key).equals(publicKey)
          || offer.getBytes(StandardCharsets.UTF_8).length > 16384) {
        throw new IllegalArgumentException("Invalid P2P offer");
      }
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException("Invalid P2P offer");
    }
    return new P2pOffer(signalId, environmentId, daemonInstanceId, publicKey, offer);
  }

  private static FileGrantFrame parseFileGrant(ObjectNode node) {
    String mode = JsonCodecSupport.requiredText(node, "mode", "frame");
    UUID request = relayUuid(node, "requestId");
    Long space = relayId(node, "chatSpaceId");
    String key = JsonCodecSupport.requiredText(node, "publicKey", "frame");
    if ("read".equals(mode)) {
      JsonCodecSupport.requireFields(
          node,
          Set.of(
              "type", "mode", "requestId", "chatSpaceId", "publicKey", "operationId", "receiptId"),
          "frame");
      return new FileGrantFrame(
          request,
          space,
          key,
          null,
          relayUuid(node, "operationId"),
          null,
          null,
          null,
          null,
          relayId(node, "receiptId"));
    }
    if (!"upload".equals(mode)) {
      throw new IllegalArgumentException("Invalid file grant mode");
    }
    Set<String> base =
        Set.of(
            "type",
            "mode",
            "requestId",
            "chatSpaceId",
            "publicKey",
            "environmentId",
            "cwd",
            "operationId");
    Long sessionId;
    Long threadId;
    UUID createKey;
    if (node.has("sessionId") || node.has("threadId")) {
      Set<String> required = new LinkedHashSet<>(base);
      required.add("sessionId");
      required.add("threadId");
      JsonCodecSupport.requireFields(node, required, "frame");
      sessionId = relayId(node, "sessionId");
      threadId = relayId(node, "threadId");
      createKey = null;
    } else {
      Set<String> required = new LinkedHashSet<>(base);
      required.add("createKey");
      JsonCodecSupport.requireFields(node, required, "frame");
      sessionId = null;
      threadId = null;
      createKey = relayUuid(node, "createKey");
    }
    return new FileGrantFrame(
        request,
        space,
        key,
        relayId(node, "environmentId"),
        relayUuid(node, "operationId"),
        JsonCodecSupport.requiredText(node, "cwd", "frame"),
        sessionId,
        threadId,
        createKey,
        null);
  }

  private static Long relayId(ObjectNode node, String name) {
    return parseId(JsonCodecSupport.requiredText(node, name, "frame"), "frame." + name);
  }

  private static Long parseId(String value, String field) {
    try {
      return DecimalLongs.parsePositive(value, field);
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException(field + " must be a canonical positive decimal string");
    }
  }

  private static UUID relayUuid(ObjectNode node, String name) {
    return parseUuid(JsonCodecSupport.requiredText(node, name, "frame"), "frame." + name);
  }

  /**
   * 编码连接建立后的第一条 {@code connected} 帧；携带本地事件节点、本次物理连接身份与服务端实际使用的文本 heartbeat 间隔，客户端以该间隔推导失联预算，不写死默认值。
   */
  String connected(UUID eventNodeId, UUID connectionId, long heartbeatIntervalMillis) {
    Objects.requireNonNull(eventNodeId, "eventNodeId");
    Objects.requireNonNull(connectionId, "connectionId");
    if (heartbeatIntervalMillis <= 0) {
      throw new IllegalArgumentException("heartbeatIntervalMillis must be positive");
    }
    ObjectNode node = NODES.objectNode();
    node.put("type", "connected");
    node.put("eventNodeId", eventNodeId.toString());
    node.put("connectionId", connectionId.toString());
    node.put("heartbeatIntervalMillis", Long.toString(heartbeatIntervalMillis));
    return write(node);
  }

  /** 编码已接受的完整名单 revision 及每项 pending 的初次登记 revision。 */
  String ideUseAccepted(long revision, List<IntentRevision> intents) {
    if (revision <= 0) {
      throw new IllegalArgumentException("revision must be positive");
    }
    ObjectNode node = NODES.objectNode();
    node.put("type", "ide-use-accepted");
    node.put("revision", Long.toString(revision));
    var items = node.putArray("intents");
    for (IntentRevision intent : intents) {
      ObjectNode item = items.addObject();
      item.put("viewId", intent.viewId().toString());
      item.put("claimId", intent.claimId().toString());
      item.put("intentRevision", Long.toString(intent.intentRevision()));
    }
    return write(node);
  }

  /** 编码 {@code subscribed} ack 帧（{@code cursor} 为 canonical 非负十进制）。 */
  String subscribed(ResourceKey resource, String cursor) {
    if (resource.kind() == ResourceKind.THREAD_TREE) {
      canonicalTreeCursor(cursor, "subscribed.cursor");
      return subscribedNode(resource, cursor);
    }
    return subscribed(resource, Long.parseLong(canonicalCursor(cursor, "subscribed.cursor")));
  }

  String subscribed(ResourceKey resource, long cursor) {
    if (resource.kind() == ResourceKind.THREAD_TREE) {
      throw new IllegalArgumentException("thread-tree requires an opaque cursor");
    }
    if (cursor < 0) {
      throw new IllegalArgumentException("cursor must be non-negative");
    }
    // Thread snapshot subscriptions use a zero ack cursor; Thread.version remains business data.
    if (resource.kind() == ResourceKind.THREAD) {
      cursor = 0;
    }
    // 提示型资源没有持久游标：全局资源与按 key 提示的 Tree 资源 ack 恒为 0。
    if (cursor != 0 && isHintResource(resource.kind())) {
      throw new IllegalArgumentException("hint resource cursor must be zero");
    }
    return subscribedNode(resource, Long.toString(cursor));
  }

  String directorySubscribed(ResourceKey resource, UUID subscriptionId) {
    ObjectNode node = NODES.objectNode();
    node.put("type", "subscribed");
    node.set("resource", resourceNode(resource));
    node.put("subscriptionId", subscriptionId.toString());
    return write(node);
  }

  private String subscribedNode(ResourceKey resource, String cursor) {
    ObjectNode node = NODES.objectNode();
    node.put("type", "subscribed");
    node.set("resource", resourceNode(resource));
    node.put("cursor", cursor);
    return write(node);
  }

  /**
   * 编码 {@code event} 帧：统一 {@code {type,resource,name,data}}；前进事件额外携带 canonical {@code
   * cursor}（本次前进到的值），realtime 事件的 {@code data} 为 realtime codec JSON 对象。
   *
   * <p>Thread snapshot 和 realtime event 不带 cursor。
   */
  Consumer<OutputStream> event(ResourceKey resource, Signal signal) {
    return event(resource, signal, null);
  }

  Consumer<OutputStream> event(ResourceKey resource, Signal signal, UUID subscriptionId) {
    Objects.requireNonNull(signal, "signal");
    ObjectNode node = NODES.objectNode();
    node.put("type", "event");
    node.set("resource", resourceNode(resource));
    if (signal instanceof Signal.ThreadSnapshot snapshot) {
      if (resource.kind() != ResourceKind.THREAD) {
        throw new IllegalArgumentException("thread snapshot signal requires a thread resource");
      }
      node.put("name", "snapshot");
      node.putPOJO("data", snapshot.snapshot());
    } else if (signal instanceof Signal.Realtime realtime) {
      if (resource.kind() != ResourceKind.THREAD) {
        throw new IllegalArgumentException("realtime signal requires a thread resource");
      }
      node.put("name", "realtime");
      node.set("data", realtimeCodec.encodeNode(realtime.event()));
    } else if (signal instanceof Signal.ChatSpaceTreeSnapshot snapshot) {
      if (resource.kind() != ResourceKind.CHAT_SPACE_TREE) {
        throw new IllegalArgumentException("chat-space-tree snapshot requires a tree resource");
      }
      node.put("name", "snapshot");
      node.put("subscriptionId", subscriptionId.toString());
      ObjectNode data = node.putObject("data");
      data.putPOJO("groups", snapshot.snapshot().groups());
      data.putPOJO("sessions", snapshot.snapshot().sessions());
    } else if (signal instanceof Signal.ChatSpaceTreeDelta delta) {
      if (resource.kind() != ResourceKind.CHAT_SPACE_TREE) {
        throw new IllegalArgumentException("chat-space-tree delta requires a tree resource");
      }
      node.put("name", "delta");
      node.put("subscriptionId", subscriptionId.toString());
      node.putPOJO("data", delta.delta());
    } else if (signal instanceof Signal.ThreadTreeSnapshot snapshot) {
      if (resource.kind() != ResourceKind.THREAD_TREE) {
        throw new IllegalArgumentException(
            "thread-tree snapshot signal requires the thread-tree resource");
      }
      node.put("name", "snapshot");
      node.put("cursor", canonicalTreeCursor(snapshot.cursor(), "thread-tree snapshot cursor"));
      ObjectNode data = NODES.objectNode();
      data.putPOJO("nodes", snapshot.nodes());
      node.set("data", data);
    } else if (signal instanceof Signal.ThreadTreeDelta delta) {
      if (resource.kind() != ResourceKind.THREAD_TREE) {
        throw new IllegalArgumentException("thread-tree delta requires the thread-tree resource");
      }
      node.put("name", "delta");
      node.put("cursor", canonicalTreeCursor(delta.delta().cursor(), "thread-tree delta cursor"));
      ObjectNode data = NODES.objectNode();
      data.put(
          "fromCursor",
          canonicalTreeCursor(delta.delta().fromCursor(), "thread-tree delta fromCursor"));
      data.putPOJO("nodes", delta.delta().nodes());
      data.putPOJO("removedThreadIds", delta.delta().removedThreadIds());
      node.set("data", data);
    } else if (signal instanceof Signal.ActorThreadsChanged) {
      if (resource.kind() != ResourceKind.ACTOR_THREADS) {
        throw new IllegalArgumentException(
            "actor thread change requires the actor-threads resource");
      }
      node.put("name", "changed");
      node.set("data", NODES.objectNode());
    } else if (signal instanceof Signal.InteractionsChanged interactionsChanged) {
      if (resource.kind() != ResourceKind.INTERACTIONS) {
        throw new IllegalArgumentException(
            "interactions change signal requires the interactions resource");
      }
      node.put("name", "changed");
      ObjectNode data = NODES.objectNode();
      data.put("rootThreadId", interactionsChanged.rootThreadId().toString());
      node.set("data", data);
    } else if (signal instanceof Signal.EnvironmentChanged) {
      if (resource.kind() != ResourceKind.ENVIRONMENTS) {
        throw new IllegalArgumentException(
            "environment change signal requires the environments resource");
      }
      node.put("name", "changed");
      node.set("data", NODES.objectNode());
    } else if (signal instanceof Signal.ChatSpaceChanged) {
      if (resource.kind() != ResourceKind.CHAT_SPACE) {
        throw new IllegalArgumentException("chat-space change requires a chat-space resource");
      }
      node.put("name", "changed");
      node.set("data", NODES.objectNode());
    } else if (signal instanceof Signal.PersonalChanged personal) {
      if (!resource.kind().personalHint() || resource.kind() != personal.kind()) {
        throw new IllegalArgumentException("personal change requires its matching resource");
      }
      node.put("name", "changed");
      node.set("data", NODES.objectNode());
    } else if (signal instanceof Signal.ChatSpacesChanged) {
      if (resource.kind() != ResourceKind.CHAT_SPACES) {
        throw new IllegalArgumentException("chat-spaces change requires a chat-spaces resource");
      }
      node.put("name", "changed");
      node.set("data", NODES.objectNode());
    } else if (signal instanceof Signal.Resync) {
      throw new IllegalArgumentException("resync signal is not an event frame");
    } else {
      throw new IllegalArgumentException("unsupported signal: " + signal.getClass().getName());
    }
    return output -> snapshotMapper.writeValue(output, node);
  }

  /**
   * 编码 {@code snapshot-ref} 帧：单帧放不下的权威快照按资源逻辑交付，正文由客户端回读 HTTP 权威事实。
   *
   * <p>Thread 必须传入真实 DTO {@code version}（{@code version} 是顶层字段，与 {@code resource} 同级）；两种树都不允许携带
   * {@code version}。缺失或越界的 {@code version} 是编码错误，绝不合成替代值。
   */
  String snapshotRef(ResourceKey resource, Long version, String fingerprint) {
    return snapshotRef(resource, version, fingerprint, null);
  }

  String snapshotRef(ResourceKey resource, Long version, String fingerprint, UUID subscriptionId) {
    boolean thread = resource.kind() == ResourceKind.THREAD;
    if (!thread
        && resource.kind() != ResourceKind.THREAD_TREE
        && resource.kind() != ResourceKind.CHAT_SPACE_TREE) {
      throw new IllegalArgumentException("snapshot-ref requires a thread or tree resource");
    }
    if (thread
        ? fingerprint == null || !fingerprint.matches("[0-9a-f]{64}")
        : fingerprint != null) {
      throw new IllegalArgumentException("only thread snapshot-ref requires a SHA-256 fingerprint");
    }
    if (thread && version == null) {
      throw new IllegalArgumentException("thread snapshot-ref requires the snapshot version");
    }
    if (thread && version < 0) {
      throw new IllegalArgumentException("thread snapshot-ref version must be non-negative");
    }
    if (!thread && version != null) {
      throw new IllegalArgumentException("tree snapshot-ref must not carry a version");
    }
    ObjectNode node = NODES.objectNode();
    node.put("type", "snapshot-ref");
    node.set("resource", resourceNode(resource));
    if (subscriptionId != null) {
      node.put("subscriptionId", subscriptionId.toString());
    }
    if (version != null) {
      node.put("version", Long.toString(version));
      node.put("fingerprint", fingerprint);
    }
    return write(node);
  }

  /** 仅在超限时流式摘要实际投影，包含 baseEntryId 和 entries，避免混淆全量与增量。 */
  String fingerprint(Signal.ThreadSnapshot snapshot) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      snapshotMapper.writeValue(
          new DigestOutputStream(OutputStream.nullOutputStream(), digest), snapshot.snapshot());
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }

  /** 编码 {@code resync} 帧。 */
  String resync(ResourceKey resource) {
    return resync(resource, null);
  }

  String resync(ResourceKey resource, UUID subscriptionId) {
    ObjectNode node = NODES.objectNode();
    node.put("type", "resync");
    node.set("resource", resourceNode(resource));
    if (subscriptionId != null) {
      node.put("subscriptionId", subscriptionId.toString());
    }
    return write(node);
  }

  /** 编码连接级 {@code heartbeat} 帧；不绑定资源、不携带游标。 */
  String heartbeat() {
    ObjectNode node = NODES.objectNode();
    node.put("type", "heartbeat");
    return write(node);
  }

  /** 编码 {@code error} 帧（连接级，不含 resource）。 */
  String error(String code, String message) {
    ObjectNode node = NODES.objectNode();
    node.put("type", "error");
    node.put("code", code);
    node.put("message", message);
    return write(node);
  }

  /** 编码 {@code error} 帧（资源级，附带 resource 供客户端定位）。 */
  String error(String code, String message, ResourceKey resource) {
    return error(code, message, resource, null);
  }

  String error(String code, String message, ResourceKey resource, UUID subscriptionId) {
    ObjectNode node = NODES.objectNode();
    node.put("type", "error");
    node.put("code", code);
    node.put("message", message);
    node.set("resource", resourceNode(resource));
    if (subscriptionId != null) {
      node.put("subscriptionId", subscriptionId.toString());
    }
    return write(node);
  }

  /** 解析 canonical UUID，并去掉共同解析器回显的原始值。 */
  static UUID parseUuid(String value, String field) {
    try {
      return Uuids.parseCanonical(value, field);
    } catch (IllegalArgumentException error) {
      String message =
          value == null ? field + " must not be null" : field + " must be a canonical UUID";
      throw new IllegalArgumentException(message);
    }
  }

  private static IdeBrowserUse parseIdeUse(ObjectNode node) {
    JsonNode viewsNode = node.get("views");
    if (viewsNode == null || !viewsNode.isArray()) {
      throw new IllegalArgumentException("frame.views must be a JSON array");
    }
    if (viewsNode.size() > IdeBrowserUse.MAX_VIEWS) {
      throw new IllegalArgumentException(
          "frame.views must contain at most " + IdeBrowserUse.MAX_VIEWS + " entries");
    }
    List<IdeBrowserUseView> views = new ArrayList<>(viewsNode.size());
    for (JsonNode item : viewsNode) {
      ObjectNode view = JsonCodecSupport.object(item, "frame.views[]");
      try {
        String environmentId =
            JsonCodecSupport.requiredText(view, "environmentId", "frame.views[]");
        String viewId = JsonCodecSupport.requiredText(view, "viewId", "frame.views[]");
        String claimId = JsonCodecSupport.requiredText(view, "claimId", "frame.views[]");
        if (view.has("bindingEpoch")) {
          JsonCodecSupport.requireFields(view, IDE_USE_BOUND_VIEW_FIELDS, "frame.views[]");
          long epoch =
              DecimalLongs.parsePositive(
                  JsonCodecSupport.requiredText(view, "bindingEpoch", "frame.views[]"),
                  "bindingEpoch");
          views.add(IdeBrowserUseView.parse(environmentId, viewId, claimId, epoch));
        } else {
          views.add(
              new IdeBrowserUseView(
                  EnvironmentId.parse(environmentId),
                  parseUuid(viewId, "viewId"),
                  parseUuid(claimId, "claimId"),
                  null,
                  IdeOpenIntent.decode(view, IDE_USE_VIEW_REQUIRED_FIELDS)));
        }
      } catch (RuntimeException error) {
        // 不回显非法输入：EnvironmentId 等解析异常可能携带原始字符串。
        throw new IllegalArgumentException("frame.views[] is invalid", error);
      }
    }
    String browserSessionId = JsonCodecSupport.requiredText(node, "browserSessionId", "frame");
    try {
      long revision =
          DecimalLongs.parsePositive(
              JsonCodecSupport.requiredText(node, "revision", "frame"), "revision");
      return IdeBrowserUse.parse(
          browserSessionId,
          revision,
          views,
          JsonCodecSupport.requiredText(node, "publicKey", "frame"));
    } catch (RuntimeException error) {
      throw new IllegalArgumentException("frame ide-use is invalid", error);
    }
  }

  private static ResourceKey parseResource(JsonNode value) {
    ObjectNode node = JsonCodecSupport.object(value, "frame.resource");
    String kindName = JsonCodecSupport.requiredText(node, "kind", "frame.resource");
    if (THREAD.equals(kindName)) {
      return new ResourceKey(ResourceKind.THREAD, resourceId(node));
    }
    if (THREAD_TREE.equals(kindName)) {
      return new ResourceKey(ResourceKind.THREAD_TREE, resourceId(node));
    }
    if (CHAT_SPACE.equals(kindName)) {
      return new ResourceKey(ResourceKind.CHAT_SPACE, resourceId(node));
    }
    if (CHAT_SPACE_TREE.equals(kindName)) {
      return new ResourceKey(ResourceKind.CHAT_SPACE_TREE, resourceId(node));
    }
    if (ACTOR_THREADS.equals(kindName)) {
      JsonCodecSupport.requireFields(node, GLOBAL_RESOURCE_FIELDS, "frame.resource");
      return new ResourceKey(ResourceKind.ACTOR_THREADS, null);
    }
    if (INTERACTIONS.equals(kindName)) {
      JsonCodecSupport.requireFields(node, GLOBAL_RESOURCE_FIELDS, "frame.resource");
      return new ResourceKey(ResourceKind.INTERACTIONS, null);
    }
    if (WORKBENCH_TABS.equals(kindName)) {
      JsonCodecSupport.requireFields(node, GLOBAL_RESOURCE_FIELDS, "frame.resource");
      return new ResourceKey(ResourceKind.WORKBENCH_TABS, null);
    }
    if (ASSETS.equals(kindName)) {
      JsonCodecSupport.requireFields(node, GLOBAL_RESOURCE_FIELDS, "frame.resource");
      return new ResourceKey(ResourceKind.ASSETS, null);
    }
    if (SCHEDULES.equals(kindName)) {
      JsonCodecSupport.requireFields(node, GLOBAL_RESOURCE_FIELDS, "frame.resource");
      return new ResourceKey(ResourceKind.SCHEDULES, null);
    }
    if (CHAT_SPACES.equals(kindName)) {
      JsonCodecSupport.requireFields(node, GLOBAL_RESOURCE_FIELDS, "frame.resource");
      return new ResourceKey(ResourceKind.CHAT_SPACES, null);
    }
    if (ENVIRONMENTS.equals(kindName)) {
      JsonCodecSupport.requireFields(node, GLOBAL_RESOURCE_FIELDS, "frame.resource");
      return new ResourceKey(ResourceKind.ENVIRONMENTS, null);
    }
    throw new IllegalArgumentException("unrecognized frame.resource.kind");
  }

  private static Long resourceId(ObjectNode node) {
    JsonCodecSupport.requireFields(node, RESOURCE_FIELDS, "frame.resource");
    return parseId(
        JsonCodecSupport.requiredText(node, "id", "frame.resource"), "frame.resource.id");
  }

  private static ObjectNode resourceNode(ResourceKey resource) {
    ObjectNode node = NODES.objectNode();
    switch (resource.kind()) {
      case THREAD -> node.put("kind", THREAD);
      case THREAD_TREE -> node.put("kind", THREAD_TREE);
      case CHAT_SPACE -> node.put("kind", CHAT_SPACE);
      case CHAT_SPACE_TREE -> node.put("kind", CHAT_SPACE_TREE);
      case WORKBENCH_TABS -> node.put("kind", WORKBENCH_TABS);
      case ASSETS -> node.put("kind", ASSETS);
      case SCHEDULES -> node.put("kind", SCHEDULES);
      case CHAT_SPACES -> node.put("kind", CHAT_SPACES);
      case ACTOR_THREADS -> node.put("kind", ACTOR_THREADS);
      case INTERACTIONS -> node.put("kind", INTERACTIONS);
      case ENVIRONMENTS -> node.put("kind", ENVIRONMENTS);
    }
    if (resource.id() != null
        && !resource.kind().personalHint()
        && resource.kind() != ResourceKind.CHAT_SPACES) {
      node.put("id", resource.id().toString());
    }
    return node;
  }

  /** 提示型（无持久游标）资源：ack cursor 恒为 0，只提示回读。 */
  private static boolean isHintResource(ResourceKind kind) {
    return kind == ResourceKind.THREAD
        || kind == ResourceKind.CHAT_SPACE
        || kind.personalHint()
        || kind == ResourceKind.CHAT_SPACES
        || kind == ResourceKind.ACTOR_THREADS
        || kind == ResourceKind.INTERACTIONS
        || kind == ResourceKind.ENVIRONMENTS;
  }

  private static String canonicalTreeCursor(String value, String field) {
    if (!value.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException(field + " must be a lowercase SHA-256 hex cursor");
    }
    return value;
  }

  private static String canonicalCursor(String value, String field) {
    if (!value.matches("0|[1-9][0-9]*")) {
      throw new IllegalArgumentException(field + " must be a canonical non-negative decimal");
    }
    try {
      Long.parseLong(value);
    } catch (NumberFormatException error) {
      throw new IllegalArgumentException(field + " is out of range", error);
    }
    return value;
  }

  private static String write(ObjectNode node) {
    try {
      return MAPPER.writeValueAsString(node);
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot encode event frame", error);
    }
  }

  /** 保持声明顺序的错误消息与校验语义。 */
  private static Set<String> orderedSet(String... values) {
    return Collections.unmodifiableSet(new LinkedHashSet<>(List.of(values)));
  }
}
