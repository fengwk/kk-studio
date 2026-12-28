package fun.fengwk.kkstudio.harness.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

class ThreadCommandPayloadJsonCodecTest {

  private static final ExecutionSelection EXECUTION = new ExecutionSelection("builtin", "{}");
  private final ThreadCommandPayloadJsonCodec codec = new ThreadCommandPayloadJsonCodec();

  @Test
  void roundTripsSupportedPayloads() {
    TurnIdentity identity = identity();
    Function<UUID, TurnIdentity> resolver = Map.of(identity.controlId(), identity)::get;
    List<ThreadCommandPayload> payloads =
        List.of(
            new UserMessageCommandPayload(user("hello")),
            new CustomMessageCommandPayload(user("custom")),
            new CustomMessageCommandPayload(user("compaction"), identity));
    for (ThreadCommandPayload payload : payloads) {
      String json = codec.encode(payload);
      assertEquals(payload, codec.decode(payload.type(), json, resolver));
    }
  }

  @Test
  void requestHashUsesPayloadTypeAndCanonicalContent() {
    AgentMessage message = user("hello");
    String userHash =
        ThreadCommandPayloadJsonCodec.requestHash(new UserMessageCommandPayload(message));
    String customHash =
        ThreadCommandPayloadJsonCodec.requestHash(new CustomMessageCommandPayload(message));
    assertFalse(userHash.equals(customHash));
    assertEquals(
        userHash,
        ThreadCommandPayloadJsonCodec.requestHash(new UserMessageCommandPayload(user("hello"))));
  }

  @Test
  void rejectsWrongTypeDispatchAndMalformedInputs() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                ThreadCommandType.USER_MESSAGE,
                "{\"execution\":{\"driver\":\"builtin\",\"settings\":{}}}"));
    assertThrows(
        IllegalArgumentException.class, () -> codec.decode(ThreadCommandType.NOTIFICATION, "null"));
    assertThrows(NullPointerException.class, () -> codec.decode(null, "{}"));
    assertThrows(
        NullPointerException.class, () -> codec.decode(ThreadCommandType.NOTIFICATION, null));
  }

  /** identity 只落控制目标引用 UUID 字符串；无解析器、缺失快照或旧整包对象一律拒绝。 */
  @Test
  void encodesStableIdentityReferenceAndRejectsLegacyOrUnresolvedValues() {
    TurnIdentity identity = identity();
    Function<UUID, TurnIdentity> resolver = Map.of(identity.controlId(), identity)::get;
    for (ThreadCommandPayload payload :
        List.of(
            new UserMessageCommandPayload(user("user"), identity, null, null),
            new CustomMessageCommandPayload(user("custom"), identity))) {
      String encoded = codec.encode(payload);
      ObjectNode node = (ObjectNode) codecNode(encoded);
      assertTrue(node.get("identity").isString());
      assertEquals(identity.controlId().toString(), node.get("identity").stringValue());
      assertFalse(node.get("identity").toString().contains("actorId"));
      assertEquals(payload, codec.decode(payload.type(), encoded, resolver));
      assertThrows(IllegalArgumentException.class, () -> codec.decode(payload.type(), encoded));

      ObjectNode legacyTurnNode = (ObjectNode) codecNode(encoded);
      legacyTurnNode.set(
          "identity",
          JsonNodeFactory.instance.objectNode().put("turnId", identity.controlId().toString()));
      String legacyTurnJson = legacyTurnNode.toString();
      assertThrows(
          IllegalArgumentException.class,
          () -> codec.decode(payload.type(), legacyTurnJson, resolver));

      ObjectNode legacyActorNode = (ObjectNode) codecNode(encoded);
      legacyActorNode.set(
          "identity",
          JsonNodeFactory.instance.objectNode().put("actorId", identity.actorId().toString()));
      String legacyActorJson = legacyActorNode.toString();
      assertThrows(
          IllegalArgumentException.class,
          () -> codec.decode(payload.type(), legacyActorJson, resolver));
      assertThrows(
          IllegalArgumentException.class, () -> codec.decode(payload.type(), encoded, id -> null));
      assertThrows(
          IllegalArgumentException.class,
          () -> codec.decode(payload.type(), encoded, id -> otherTurnIdentity(identity)));
    }
  }

  @Test
  void rejectsNonCanonicalIdentityReferences() {
    TurnIdentity identity = identity();
    ObjectNode encoded =
        codec.encodeNode(new UserMessageCommandPayload(user("user"), identity, null, null));
    for (ObjectNode corrupted :
        List.of(
            withIdentity(encoded, "not-a-uuid"),
            withIdentity(encoded, identity.controlId().toString().replace("-", "")),
            withIdentityNumber(encoded))) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              codec.decode(
                  ThreadCommandType.USER_MESSAGE,
                  corrupted.toString(),
                  Map.of(identity.controlId(), identity)::get));
    }
  }

  private static ObjectNode withIdentity(ObjectNode template, String value) {
    ObjectNode copy = template.deepCopy();
    copy.put("identity", value);
    return copy;
  }

  private static ObjectNode withIdentityNumber(ObjectNode template) {
    ObjectNode copy = template.deepCopy();
    copy.put("identity", 42);
    return copy;
  }

  private static JsonNode codecNode(String json) {
    return HarnessJson.STRICT_DECIMAL.readTree(json);
  }

  private static TurnIdentity otherTurnIdentity(TurnIdentity base) {
    return new TurnIdentity(
        UUID.randomUUID(),
        base.actorId(),
        base.spaceId(),
        base.agent(),
        base.placement(),
        base.delegationPath(),
        base.authorizationEpoch());
  }

  private static TurnIdentity identity() {
    var agent =
        new TurnIdentity.AgentRef(
            UUID.fromString("00000000-0000-0000-0000-000000000001"),
            UUID.fromString("00000000-0000-0000-0000-000000000002"),
            "builtin");
    return new TurnIdentity(
        UUID.fromString("00000000-0000-0000-0000-000000000003"),
        UUID.fromString("00000000-0000-0000-0000-000000000004"),
        UUID.fromString("00000000-0000-0000-0000-000000000006"),
        agent,
        new TurnIdentity.Placement(
            UUID.fromString("00000000-0000-0000-0000-000000000007"),
            UUID.fromString("00000000-0000-0000-0000-000000000008"),
            "/work"),
        List.of(),
        0);
  }

  private static AgentMessage user(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }
}
