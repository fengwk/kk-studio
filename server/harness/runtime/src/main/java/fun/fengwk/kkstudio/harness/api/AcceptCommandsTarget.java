package fun.fengwk.kkstudio.harness.api;

import java.util.Objects;
import java.util.UUID;

/** 既有 Thread 的内部命令接受定位。 */
public final class AcceptCommandsTarget {

  private AcceptCommandsTarget() {}

  /**
   * 在既有 Thread 上继续接受 Commands。单条纯 USER_MESSAGE 批次必须省略 head / next-command-sequence
   * cursor，按当前邮箱尾部入队； 其余批次（多条混合、CUSTOM_MESSAGE、内部 spawn continuation）必须给出精确 cursor。两个 cursor
   * 字段必须同时给出或同时省略。
   */
  public record Thread(UUID threadId, UUID expectedHeadEntryId, Long expectedNextCommandSequence) {

    public Thread {
      Objects.requireNonNull(threadId, "threadId");
      if ((expectedHeadEntryId == null) != (expectedNextCommandSequence == null)) {
        throw new IllegalArgumentException(
            "expectedHeadEntryId and expectedNextCommandSequence must be provided together");
      }
      if (expectedNextCommandSequence != null && expectedNextCommandSequence <= 0) {
        throw new IllegalArgumentException("expectedNextCommandSequence must be positive");
      }
    }

    /** 便利构造：cursor-bound 请求无需显式装箱。 */
    public Thread(UUID threadId, UUID expectedHeadEntryId, long expectedNextCommandSequence) {
      this(threadId, expectedHeadEntryId, Long.valueOf(expectedNextCommandSequence));
    }

    /** 单条纯 USER_MESSAGE 批次的无 cursor 目标。 */
    public Thread(UUID threadId) {
      this(threadId, null, (Long) null);
    }

    /** 是否携带精确 cursor；单条纯 USER_MESSAGE 批次必须无 cursor，其余批次必须携带。 */
    public boolean hasCursor() {
      return expectedHeadEntryId != null;
    }
  }
}
