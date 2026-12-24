package fun.fengwk.kkstudio.harness.runtime.thread.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;

import java.util.List;
import java.util.UUID;

/** 类型化 command payload 的 role、字段与 canonical 值不变量。 */
class ThreadCommandPayloadTest {

  private static final ExecutionSelection EXECUTION = new ExecutionSelection("fake", "{}");

  @Test
  void everyPayloadReportsItsCommandType() {
    assertEquals(
        List.of(
            ThreadCommandType.USER_MESSAGE,
            ThreadCommandType.CUSTOM_MESSAGE,
            ThreadCommandType.SET_EXECUTION),
        List.of(
                new UserMessageCommandPayload(user("hello")),
                new CustomMessageCommandPayload(user("custom")),
                new SetExecutionCommandPayload(EXECUTION))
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
  void appendTurnMustMatchFrozenTurnIdentity() {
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
    assertEquals(
        turnId,
        new UserMessageCommandPayload(user("append"), identity, turnId, null, null)
            .appendToTurnId());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new UserMessageCommandPayload(
                user("append"),
                identity,
                UUID.fromString("00000000-0000-0000-0000-000000000099"),
                null,
                null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new UserMessageCommandPayload(user("append"), null, turnId, null, null));
  }

  /** SET_EXECUTION 保存完整的 execution selection，缺失选择必须拒绝。 */
  @Test
  void settingPayloadsEnforceCanonicalValuesAndAtomicExecution() {
    assertEquals(EXECUTION, new SetExecutionCommandPayload(EXECUTION).execution());
    assertThrows(NullPointerException.class, () -> new SetExecutionCommandPayload(null));
  }

  /** 消息类命令是 user-like 终止输入，绝不是 SET_* prefix 设置命令。 */
  @Test
  void classifiesMessageAndSettingCommandTypes() {
    assertTrue(ThreadCommandType.USER_MESSAGE.isMessage());
    assertTrue(ThreadCommandType.CUSTOM_MESSAGE.isMessage());
    assertFalse(ThreadCommandType.SET_EXECUTION.isMessage());
    assertFalse(ThreadCommandType.USER_MESSAGE.isSetting());
    assertFalse(ThreadCommandType.CUSTOM_MESSAGE.isSetting());
    assertTrue(ThreadCommandType.SET_EXECUTION.isSetting());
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
