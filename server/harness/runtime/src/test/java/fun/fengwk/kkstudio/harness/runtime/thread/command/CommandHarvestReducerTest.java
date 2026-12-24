package fun.fengwk.kkstudio.harness.runtime.thread.command;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

class CommandHarvestReducerTest {

  private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");
  private static final BranchSettings BASE =
      new BranchSettings(
          UUID.nameUUIDFromBytes("coding".getBytes(StandardCharsets.UTF_8)),
          new ExecutionSelection("builtin", "{}"));

  @Test
  void appliesExecutionSettingsInSequenceAndIgnoresMessages() {
    ExecutionSelection replacement = new ExecutionSelection("builtin", "{\"model\":\"new\"}");
    BranchSettings result =
        reduce(
            id(7L),
            BASE,
            List.of(
                queued(id(1L), 1L, new UserMessageCommandPayload(user("hello"))),
                queued(id(2L), 2L, new SetExecutionCommandPayload(replacement)),
                queued(id(3L), 3L, new CustomMessageCommandPayload(user("custom")))));
    assertEquals(BASE.withExecution(replacement), result);
  }

  @Test
  void rejectsWrongThreadNonQueuedAndNonMonotonicCommands() {
    assertThrows(NullPointerException.class, () -> reduce(null, BASE, List.of()));
    ThreadCommand foreign = queued(id(1L), 1L, setting(), id(8L));
    ThreadCommand applied =
        new ThreadCommand(
            id(7L),
            2L,
            ThreadCommandType.SET_EXECUTION,
            null,
            id(2L),
            hash(setting()),
            id(99L),
            null,
            null,
            CREATED,
            null);
    ThreadCommand cancelled =
        new ThreadCommand(
            id(7L),
            3L,
            setting(),
            id(3L),
            hash(setting()),
            null,
            id(3L),
            CREATED.plusSeconds(1),
            CREATED);
    assertThrows(IllegalArgumentException.class, () -> reduce(id(7L), BASE, List.of(foreign)));
    assertThrows(IllegalArgumentException.class, () -> reduce(id(7L), BASE, List.of(applied)));
    assertThrows(IllegalArgumentException.class, () -> reduce(id(7L), BASE, List.of(cancelled)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            reduce(
                id(7L),
                BASE,
                List.of(queued(id(4L), 2L, setting()), queued(id(5L), 1L, setting()))));
  }

  @Test
  void emptyCommandListLeavesSettingsUnchanged() {
    assertEquals(BASE, reduce(id(7L), BASE, List.of()));
  }

  private static BranchSettings reduce(
      UUID threadId, BranchSettings base, List<ThreadCommand> commands) {
    return new CommandHarvestReducer().reduce(threadId, base, commands);
  }

  private static ThreadCommandPayload setting() {
    return new SetExecutionCommandPayload(new ExecutionSelection("builtin", "{}"));
  }

  private static String hash(ThreadCommandPayload payload) {
    return ThreadCommandPayloadJsonCodec.requestHash(payload);
  }

  private static ThreadCommand queued(UUID commandId, long sequence, ThreadCommandPayload payload) {
    return queued(commandId, sequence, payload, id(7L));
  }

  private static ThreadCommand queued(
      UUID commandId, long sequence, ThreadCommandPayload payload, UUID threadId) {
    return new ThreadCommand(
        threadId, sequence, payload, commandId, hash(payload), null, null, null, CREATED);
  }

  private static AgentMessage user(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }
}
