package fun.fengwk.kkstudio.harness.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

class ThreadCommandPayloadJsonCodecTest {

  private static final ExecutionSelection EXECUTION = new ExecutionSelection("builtin", "{}");
  private final ThreadCommandPayloadJsonCodec codec = new ThreadCommandPayloadJsonCodec();

  @Test
  void roundTripsSupportedPayloads() {
    List<ThreadCommandPayload> payloads =
        List.of(
            new UserMessageCommandPayload(user("hello")),
            new CustomMessageCommandPayload(user("custom")),
            new CustomMessageCommandPayload(user("compaction"), identity()),
            new SetExecutionCommandPayload(EXECUTION));
    for (ThreadCommandPayload payload : payloads) {
      assertEquals(payload, codec.decode(payload.type(), codec.encode(payload)));
    }
  }

  @Test
  void encodesExecutionWithoutTypeDiscriminator() {
    assertEquals(
        "{\"execution\":{\"driver\":\"builtin\",\"settings\":{}}}",
        codec.encode(new SetExecutionCommandPayload(EXECUTION)));
  }

  @Test
  void decodesStrictExecutionPayload() {
    assertEquals(
        new SetExecutionCommandPayload(EXECUTION),
        codec.decode(
            ThreadCommandType.SET_EXECUTION,
            "{\"execution\":{\"driver\":\"builtin\",\"settings\":{}}}"));
    for (String json :
        List.of(
            "{}",
            "{\"execution\":{\"driver\":\"builtin\"}}",
            "{\"execution\":{\"driver\":\" builtin\",\"settings\":{}}}",
            "{\"execution\":{\"driver\":\"builtin\",\"settings\":{},\"extra\":1}}",
            "{\"execution\":{\"driver\":\"builtin\",\"settings\":{}}} {}")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> codec.decode(ThreadCommandType.SET_EXECUTION, json));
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
    String executionJson = codec.encode(new SetExecutionCommandPayload(EXECUTION));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(ThreadCommandType.USER_MESSAGE, executionJson));
    assertThrows(
        IllegalArgumentException.class,
        () -> codec.decode(ThreadCommandType.SET_EXECUTION, "null"));
    assertThrows(NullPointerException.class, () -> codec.decode(null, "{}"));
    assertThrows(
        NullPointerException.class, () -> codec.decode(ThreadCommandType.SET_EXECUTION, null));
  }

  /** 命令中的 identity 沿用严格边界：未知字段与错误类型都是 IllegalArgumentException。 */
  @Test
  void rejectsUnknownOrWrongTypedIdentityFields() {
    List<ThreadCommandPayload> payloads =
        List.of(
            new UserMessageCommandPayload(user("user"), identity(), null, null, null),
            new CustomMessageCommandPayload(user("custom"), identity()));
    for (ThreadCommandPayload payload : payloads) {
      ObjectNode encoded = codec.encodeNode(payload);
      for (Consumer<ObjectNode> corruption :
          List.<Consumer<ObjectNode>>of(
              node -> node.put("version", 7),
              node -> ((ObjectNode) node.get("agent")).put("settings", "legacy"),
              node -> node.put("actorId", 123),
              node -> node.put("turnId", "not-a-uuid"),
              node -> node.put("spaceId", "not-a-uuid"),
              node -> node.put("delegationPath", "not-an-array"),
              node -> ((ObjectNode) node.get("agent")).put("driverId", 1),
              node -> ((ObjectNode) node.get("placement")).put("environmentOwnerId", 1))) {
        ObjectNode corrupted = encoded.deepCopy();
        corruption.accept((ObjectNode) corrupted.get("identity"));
        var error =
            assertThrows(
                IllegalArgumentException.class,
                () -> codec.decode(payload.type(), corrupted.toString()),
                corrupted::toString);
        assertEquals("malformed " + payload.type() + ".identity JSON", error.getMessage());
      }
    }
  }

  @Test
  void rejectsLegacyAndIncompleteIdentityFields() {
    List<ThreadCommandPayload> payloads =
        List.of(
            new UserMessageCommandPayload(user("user"), identity(), null, null, null),
            new CustomMessageCommandPayload(user("custom"), identity()));
    for (ThreadCommandPayload payload : payloads) {
      ObjectNode encoded = codec.encodeNode(payload);
      for (Consumer<ObjectNode> corruption :
          List.<Consumer<ObjectNode>>of(
              node -> {
                node.remove("spaceId");
                node.put("authorizationSource", "{}");
              },
              node -> node.remove("spaceId"),
              node -> node.remove("delegationPath"),
              node -> node.remove("placement"),
              node -> ((ObjectNode) node.get("placement")).remove("environmentOwnerId"),
              node -> node.remove("acceptedHeadEntryId"))) {
        ObjectNode corrupted = encoded.deepCopy();
        corruption.accept((ObjectNode) corrupted.get("identity"));
        var error =
            assertThrows(
                IllegalArgumentException.class,
                () -> codec.decode(payload.type(), corrupted.toString()),
                corrupted::toString);
        assertEquals("malformed " + payload.type() + ".identity JSON", error.getMessage());
      }
    }
  }

  private static TurnIdentity identity() {
    BranchSettings settings =
        new BranchSettings(
            UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)), EXECUTION);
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
        UUID.fromString("00000000-0000-0000-0000-000000000005"),
        0);
  }

  private static AgentMessage user(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }
}
