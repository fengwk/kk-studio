package fun.fengwk.kkstudio.harness.api.command;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.hash.Sha256;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 不可变的 durable Thread mailbox command aggregate。
 *
 * <p>身份为 {@code (threadId, sequence)}，不携带 surrogate id。生命周期 state 由两个 nullable terminal marker
 * 派生；不存储 status 或 appliedAt 投影。{@code requestHash} 是客户端 raw 命令（含 ordered contents 与 uploadId）的
 * canonical SHA-256，与 {@code idempotencyKey} 及 {@code keyKind} 一起构成幂等键：同 id + 同 hash 精确重放，同 id + 不同
 * hash 冲突。
 *
 * <p>{@code type} 与 {@code payload} 分别持久化：排队与已取消的命令保留 payload，已应用的命令只保留类型、请求指纹与应用坐标，payload 清空。
 *
 * <p>CANCELLED 必须 {@code stopRequestId} 与 {@code cancelledAt} 成对出现且 applied 为空：{@code
 * stopRequestId} 是取消它的那次 Stop 的 stopRequestId（queued-only receipt 的幂等键）。
 */
public record ThreadCommand(
    Long threadId,
    long sequence,
    ThreadCommandType type,
    @Nullable ThreadCommandPayload payload,
    UUID idempotencyKey,
    String requestHash,
    Long appliedEntryId,
    UUID stopRequestId,
    Instant cancelledAt,
    Instant createdAt,
    Long submittedBy,
    CommandKeyKind keyKind) {

  public ThreadCommand(
      Long threadId,
      long sequence,
      ThreadCommandType type,
      ThreadCommandPayload payload,
      UUID idempotencyKey,
      String requestHash,
      Long appliedEntryId,
      UUID stopRequestId,
      Instant cancelledAt,
      Instant createdAt,
      Long submittedBy) {
    this(
        threadId,
        sequence,
        type,
        payload,
        idempotencyKey,
        requestHash,
        appliedEntryId,
        stopRequestId,
        cancelledAt,
        createdAt,
        submittedBy,
        CommandKeyKind.EXTERNAL);
  }

  /** 以 payload 推导类型的便捷构造；payload 缺失时由 canonical 构造拒绝。 */
  public ThreadCommand(
      Long threadId,
      long sequence,
      ThreadCommandPayload payload,
      UUID idempotencyKey,
      String requestHash,
      Long appliedEntryId,
      UUID stopRequestId,
      Instant cancelledAt,
      Instant createdAt,
      Long submittedBy) {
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
        submittedBy,
        CommandKeyKind.EXTERNAL);
  }

  public ThreadCommand(
      Long threadId,
      long sequence,
      ThreadCommandPayload payload,
      UUID idempotencyKey,
      String requestHash,
      Long appliedEntryId,
      UUID stopRequestId,
      Instant cancelledAt,
      Instant createdAt,
      Long submittedBy,
      CommandKeyKind keyKind) {
    this(
        threadId,
        sequence,
        Objects.requireNonNull(payload, "payload").type(),
        payload,
        idempotencyKey,
        requestHash,
        appliedEntryId,
        stopRequestId,
        cancelledAt,
        createdAt,
        submittedBy,
        keyKind);
  }

  /** 不带用户提交者的便捷构造，例如系统通知命令。 */
  public ThreadCommand(
      Long threadId,
      long sequence,
      ThreadCommandPayload payload,
      UUID idempotencyKey,
      String requestHash,
      Long appliedEntryId,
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
    if (threadId != null && threadId <= 0) {
      throw new IllegalArgumentException("threadId must be positive");
    }
    if (appliedEntryId != null && appliedEntryId <= 0) {
      throw new IllegalArgumentException("appliedEntryId must be positive");
    }
    if (submittedBy != null && submittedBy <= 0) {
      throw new IllegalArgumentException("submittedBy must be positive");
    }
    Objects.requireNonNull(threadId, "threadId");
    if (sequence <= 0) {
      throw new IllegalArgumentException("sequence must be positive");
    }
    type = Objects.requireNonNull(type, "type");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    Objects.requireNonNull(keyKind, "keyKind");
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
    if (appliedEntryId != null && payload != null) {
      throw new IllegalArgumentException("applied commands must not carry a payload");
    }
    if (appliedEntryId == null && payload == null) {
      throw new IllegalArgumentException("queued and cancelled commands require a payload");
    }
    if (payload != null && payload.type() != type) {
      throw new IllegalArgumentException("payload type must match the command type");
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

  /**
   * 纯 QUEUED -&gt; APPLIED 迁移：附加该 command 应用到的 TURN_START Entry id 并清空 cancel marker 与 payload。只有
   * QUEUED 状态的 command 可被 markApplied；{@code appliedEntryId} 不得为 null。用户输入/配置引用其 TURN_START
   * Entry，通知引用自身的 NOTIFICATION Entry。
   */
  public ThreadCommand markApplied(Long appliedEntryId) {
    if (state() != ThreadCommandState.QUEUED) {
      throw new IllegalStateException("only QUEUED commands can be marked applied");
    }
    Objects.requireNonNull(appliedEntryId, "appliedEntryId");
    return new ThreadCommand(
        threadId,
        sequence,
        type,
        null,
        idempotencyKey,
        requestHash,
        appliedEntryId,
        null,
        null,
        createdAt,
        submittedBy,
        keyKind);
  }

  /**
   * 纯 QUEUED -&gt; CANCELLED 迁移：附加取消该 command 的 stopRequestId 与取消时间并清空 applied marker，保留 payload
   * 供退回草稿。 只有 QUEUED 状态的 command 可被 cancel。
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
        type,
        payload,
        idempotencyKey,
        requestHash,
        null,
        stopRequestId,
        cancelledAt,
        createdAt,
        submittedBy,
        keyKind);
  }
}
