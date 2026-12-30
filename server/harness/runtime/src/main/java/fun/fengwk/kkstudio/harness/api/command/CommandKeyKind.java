package fun.fengwk.kkstudio.harness.api.command;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Durable namespace of a Thread mailbox request key. */
public enum CommandKeyKind {
  EXTERNAL,
  SUBAGENT_INPUT,
  JOB_RESULT,
  SCHEDULE,
  MERGE;

  /** Stable request key for a numeric invocation, not a business identity. */
  public UUID forInvocation(Long invocationId) {
    if (this != SUBAGENT_INPUT && this != JOB_RESULT) {
      throw new IllegalStateException("not an invocation command namespace");
    }
    if (invocationId == null || invocationId <= 0) {
      throw new IllegalArgumentException("invocationId must be positive");
    }
    return UUID.nameUUIDFromBytes(
        ("kk-studio/harness/command/" + name() + "/" + invocationId)
            .getBytes(StandardCharsets.UTF_8));
  }
}
