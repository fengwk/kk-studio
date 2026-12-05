package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 既有 Thread 上一次有序的内部命令接受请求。 */
public record AcceptCommandsCommand(
    AcceptCommandsTarget.Thread target, List<NewThreadCommand> commands, UUID submittedBy) {

  /** Constructs a trusted internal submission without a user Actor. */
  public AcceptCommandsCommand(
      AcceptCommandsTarget.Thread target, List<NewThreadCommand> commands) {
    this(target, commands, null);
  }

  public AcceptCommandsCommand {
    target = Objects.requireNonNull(target, "target");
    commands = requireCommandBatch(commands);
  }

  private static List<NewThreadCommand> requireCommandBatch(List<NewThreadCommand> commands) {
    Objects.requireNonNull(commands, "commands");
    if (commands.isEmpty()) {
      throw new IllegalArgumentException("commands must not be empty");
    }
    List<NewThreadCommand> copied = List.copyOf(commands);
    Set<UUID> idempotencyKeys = new HashSet<>();
    for (NewThreadCommand command : copied) {
      Objects.requireNonNull(command, "commands[]");
      if (!idempotencyKeys.add(command.idempotencyKey())) {
        throw new IllegalArgumentException(
            "commands must not contain duplicate idempotencyKey: " + command.idempotencyKey());
      }
    }
    return copied;
  }

  /**
   * 单条纯 USER_MESSAGE 批次不携带 Thread cursor（携带即输入错误）：并发追加只由按 Thread 的有序锁与幂等键保证。任何 SET_* 前缀、CUSTOM /
   * NOTIFICATION 或包含多条命令的批次仍然是 cursor-bound。
   */
  public static boolean isPureUserMessageBatch(List<NewThreadCommand> commands) {
    return commands.size() == 1
        && commands.getFirst().payload() instanceof UserMessageCommandPayload;
  }
}
