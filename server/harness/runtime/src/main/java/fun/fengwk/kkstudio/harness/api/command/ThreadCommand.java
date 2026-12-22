package fun.fengwk.kkstudio.harness.api.command;

import fun.fengwk.kkstudio.common.hash.Sha256;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 不可变的 durable Thread mailbox command aggregate。
 *
 * <p>身份为 {@code (threadId, sequence)}，不携带 surrogate id。生命周期 state 由两个 nullable terminal marker
 * 派生；不存储 status 或 appliedAt 投影。{@code requestHash} 是客户端 raw 命令（含 ordered contents 与 uploadId）的
 * canonical SHA-256，与 {@code idempotencyKey} 一起构成幂等键：同 id + 同 hash 精确重放，同 id + 不同 hash 冲突。
 *
 * <p>CANCELLED 必须 {@code stopRequestId} 与 {@code cancelledAt} 成对出现且 applied 为空：{@code
 * stopRequestId} 是取消它的那次 Stop 的 stopRequestId（queued-only receipt 的幂等键）。
 */
public record ThreadCommand(
    UUID threadId,
    long sequence,
    ThreadCommandPayload payload,
    UUID idempotencyKey,
    String requestHash,
    UUID appliedEntryId,
    UUID stopRequestId,
    Instant cancelledAt,
    Instant createdAt,
    UUID submittedBy) {

  /** Constructs a command without a user submitter, such as a Join notification. */
  public ThreadCommand(
      UUID threadId,
      long sequence,
      ThreadCommandPayload payload,
      UUID idempotencyKey,
      String requestHash,
      UUID appliedEntryId,
      UUID stopRequestId,
      Instant cancelledAt,
      Instant createdAt) {
    this(
        threadId,
        sequence,
        payload,
        idempotencyKey,
        requestHash,
        appliedEntryId,
        stopRequestId,
        cancelledAt,
        createdAt,
        null);
  }

  public ThreadCommand {
    Objects.requireNonNull(threadId, "threadId");
    if (sequence <= 0) {
      throw new IllegalArgumentException("sequence must be positive");
    }
    payload = Objects.requireNonNull(payload, "payload");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    requestHash = Sha256.requireHex(requestHash, "requestHash");
    if (appliedEntryId != null && stopRequestId != null) {
      throw new IllegalArgumentException(
          "appliedEntryId and stopRequestId must not both be present");
    }
    if (appliedEntryId != null && cancelledAt != null) {
      throw new IllegalArgumentException("appliedEntryId and cancelledAt must not both be present");
    }
    if (stopRequestId != null && cancelledAt == null) {
      throw new IllegalArgumentException(
          "stopRequestId must be paired with a non-null cancelledAt");
    }
    if (cancelledAt != null && stopRequestId == null) {
      throw new IllegalArgumentException("stopRequestId must be present when cancelled");
    }
    createdAt = Objects.requireNonNull(createdAt, "createdAt");
  }

  /** 从 durable marker 派生 QUEUED/APPLIED/CANCELLED。 */
  public ThreadCommandState state() {
    if (appliedEntryId != null) {
      return ThreadCommandState.APPLIED;
    }
    if (cancelledAt != null) {
      return ThreadCommandState.CANCELLED;
    }
    return ThreadCommandState.QUEUED;
  }

  /** 返回 typed command kind，不存储重复的 discriminator。 */
  public ThreadCommandType type() {
    return payload.type();
  }

  /**
   * 纯 QUEUED -&gt; APPLIED 迁移：附加该 command 应用到的 TURN_START Entry id 并清空 cancel marker。 只有 QUEUED 状态的
   * command 可被 markApplied；{@code appliedEntryId} 不得为 null。用户输入/配置引用其 TURN_START
   * Entry，本地追加输入可引用所属步骤内内容匹配的用户消息，通知引用自身的 NOTIFICATION Entry。
   */
  public ThreadCommand markApplied(UUID appliedEntryId) {
    if (state() != ThreadCommandState.QUEUED) {
      throw new IllegalStateException("only QUEUED commands can be marked applied");
    }
    Objects.requireNonNull(appliedEntryId, "appliedEntryId");
    return new ThreadCommand(
        threadId,
        sequence,
        payload,
        idempotencyKey,
        requestHash,
        appliedEntryId,
        null,
        null,
        createdAt,
        submittedBy);
  }

  /**
   * 纯 QUEUED -&gt; CANCELLED 迁移：附加取消该 command 的 stopRequestId 与取消时间并清空 applied marker。只有 QUEUED 状态
   * 的 command 可被 cancel。
   */
  public ThreadCommand cancel(UUID stopRequestId, Instant cancelledAt) {
    if (state() != ThreadCommandState.QUEUED) {
      throw new IllegalStateException("only QUEUED commands can be cancelled");
    }
    Objects.requireNonNull(stopRequestId, "stopRequestId");
    Objects.requireNonNull(cancelledAt, "cancelledAt");
    return new ThreadCommand(
        threadId,
        sequence,
        payload,
        idempotencyKey,
        requestHash,
        null,
        stopRequestId,
        cancelledAt,
        createdAt,
        submittedBy);
  }
}
