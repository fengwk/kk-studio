package fun.fengwk.kkstudio.harness.api.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;

import java.util.List;
import java.util.UUID;

/** 类型化 command payload 的 role、字段与 canonical 值不变量。 */
class ThreadCommandPayloadTest {

  @Test
  void everyPayloadReportsItsCommandType() {
    assertEquals(
        List.of(ThreadCommandType.USER_MESSAGE, ThreadCommandType.CUSTOM_MESSAGE),
        List.of(
                new UserMessageCommandPayload(user("hello")),
                new CustomMessageCommandPayload(user("custom")))
            .stream()
            .map(ThreadCommandPayload::type)
            .toList());
  }

  @Test
  void messagePayloadsEnforceRoles() {
    assertEquals(
        AgentMessageRole.USER, new UserMessageCommandPayload(user("hello")).message().role());
    assertEquals(
        AgentMessageRole.USER,
        new CustomMessageCommandPayload(user("custom-user")).message().role());
    assertThrows(
        IllegalArgumentException.class, () -> new UserMessageCommandPayload(assistant("answer")));
    assertThrows(
        IllegalArgumentException.class, () -> new CustomMessageCommandPayload(assistant("answer")));
    assertThrows(
        IllegalArgumentException.class, () -> new CustomMessageCommandPayload(tool("call-1")));
    assertThrows(NullPointerException.class, () -> new UserMessageCommandPayload(null));
  }

  @Test
  void appendUsesOnlyTheFrozenControlTarget() {
    UUID turnId = UUID.fromString("00000000-0000-0000-0000-000000000001");
    UUID actorId = UUID.fromString("00000000-0000-0000-0000-000000000002");
    TurnIdentity identity =
        new TurnIdentity(
            turnId,
            actorId,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(
                UUID.fromString("00000000-0000-0000-0000-000000000003"), actorId, "builtin"),
            new TurnIdentity.Placement(
                UUID.fromString("00000000-0000-0000-0000-000000000004"),
                new UUID(0L, 998L),
                "/work"),
            List.of(),
            UUID.fromString("00000000-0000-0000-0000-000000000005"),
            0L);
    var append = new UserMessageCommandPayload(user("append"), identity, null, null);
    assertTrue(append.isAppend());
    assertEquals(turnId, append.identity().turnId());
    assertFalse(new UserMessageCommandPayload(user("request")).isAppend());
    assertThrows(
        IllegalArgumentException.class,
        () -> new UserMessageCommandPayload(user("append"), identity, null, "{}"));
    var codec = new ThreadCommandPayloadJsonCodec();
    String stored = codec.encode(append);
    assertEquals(stored.indexOf(turnId.toString()), stored.lastIndexOf(turnId.toString()));
    assertTrue(stored.contains(turnId.toString()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            codec.decode(
                ThreadCommandType.USER_MESSAGE,
                "{\"appendToTurnId\":\"" + turnId + "\"," + stored.substring(1)));
  }

  @Test
  void preparationEnvelopePreservesOpaqueCanonicalObjectWithoutInterpretingIt() {
    String preparation = "{\"local\":{\"platformPrompt\":\"private prompt\",\"token\":\"secret\"}}";
    var payload = new UserMessageCommandPayload(user("hi"), null, null, preparation);
    assertEquals(preparation, payload.preparationJson());

    var codec = new ThreadCommandPayloadJsonCodec();
    var decoded =
        (UserMessageCommandPayload)
            codec.decode(ThreadCommandType.USER_MESSAGE, codec.encode(payload));
    assertEquals(preparation, decoded.preparationJson());

    assertThrows(
        IllegalArgumentException.class,
        () -> new UserMessageCommandPayload(user("hi"), null, null, "[]"));
    String unsorted = "{\"b\":1,\"a\":2}";
    assertEquals(
        unsorted,
        new UserMessageCommandPayload(user("hi"), null, null, unsorted).preparationJson());
    assertThrows(
        IllegalArgumentException.class,
        () -> new UserMessageCommandPayload(user("hi"), null, null, "{ \"b\": 1 }"));
    String oversized =
        "{\"x\":\"" + "a".repeat(UserMessageCommandPayload.MAX_PREPARATION_JSON_CHARS) + "\"}";
    assertThrows(
        IllegalArgumentException.class,
        () -> new UserMessageCommandPayload(user("hi"), null, null, oversized));
  }

  /** 用户消息与定制消息是会话消息类型。 */
  @Test
  void classifiesMessageCommandTypes() {
    assertTrue(ThreadCommandType.USER_MESSAGE.isMessage());
    assertTrue(ThreadCommandType.CUSTOM_MESSAGE.isMessage());
    assertFalse(ThreadCommandType.NOTIFICATION.isMessage());
  }

  private static AgentMessage user(String text) {
    return message(AgentMessageRole.USER, text);
  }

  private static AgentMessage assistant(String text) {
    return message(AgentMessageRole.ASSISTANT, text);
  }

  private static AgentMessage tool(String text) {
    return new AgentMessage(
        AgentMessageRole.TOOL,
        List.of(
            new ToolResultMessageContent(
                "call-1", "test", "test", List.of(new TextMessageContent(text)), false, "{}")));
  }

  private static AgentMessage message(AgentMessageRole role, String text) {
    return new AgentMessage(role, List.of(new TextMessageContent(text)));
  }
}
