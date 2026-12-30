package fun.fengwk.kkstudio.harness.api.execution;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 一次具体执行代次的不可变身份、退出证据与正交的访问资格撤销标记。
 *
 * <p>身份在登记后不可更换。逻辑 Invocation 被删除、Work 被 Stop 清掉，都不改变这一行；旧代确认也不能确认新代。
 *
 * <p>退出证据必须与种类相容：{@link ExecutionExitState#REMOTE_ACKNOWLEDGED} 只用于 Studio 之外的一方执行的
 * REMOTE、LOCAL_EXECUTION 与 JOB，{@link ExecutionExitState#STUDIO_EXITED} 与 {@link
 * ExecutionExitState#OWNER_EXITED} 只用于 Studio 本地的 DRIVER 与 TOOL。
 */
public record ExecutionExitFact(
    ExecutionIdentity identity,
    ExecutionExitState state,
    Instant registeredAt,
    Instant confirmedAt,
    Instant abandonedAt,
    Instant accessRevokedAt) {

  public ExecutionExitFact {
    identity = Objects.requireNonNull(identity, "identity");
    state = Objects.requireNonNull(state, "state");
    state.requireApplicableTo(identity.kind());
    registeredAt = Objects.requireNonNull(registeredAt, "registeredAt");
    MillisecondTime.requireMillisecondPrecision(registeredAt);
    confirmedAt = MillisecondTime.requireMillisecondPrecision(confirmedAt);
    abandonedAt = MillisecondTime.requireMillisecondPrecision(abandonedAt);
    accessRevokedAt = MillisecondTime.requireMillisecondPrecision(accessRevokedAt);
    if (accessRevokedAt != null && accessRevokedAt.isBefore(registeredAt)) {
      throw new IllegalArgumentException("access revocation cannot precede registration");
    }
    if (state == ExecutionExitState.UNCONFIRMED) {
      if (confirmedAt != null) {
        throw new IllegalArgumentException("an unconfirmed execution has no confirmation time");
      }
      if (abandonedAt != null) {
        throw new IllegalArgumentException("an unconfirmed execution has no abandonment time");
      }
    } else if (state == ExecutionExitState.ABANDONED) {
      if (confirmedAt != null) {
        throw new IllegalArgumentException("an abandoned execution has no confirmation time");
      }
      abandonedAt = Objects.requireNonNull(abandonedAt, "abandonedAt");
      if (abandonedAt.isBefore(registeredAt)) {
        throw new IllegalArgumentException("abandonment cannot precede registration");
      }
    } else {
      confirmedAt = Objects.requireNonNull(confirmedAt, "confirmedAt");
      if (confirmedAt.isBefore(registeredAt)) {
        throw new IllegalArgumentException("confirmation cannot precede registration");
      }
      if (abandonedAt != null && abandonedAt.isBefore(registeredAt)) {
        throw new IllegalArgumentException("abandonment cannot precede registration");
      }
    }
  }

  /** 本代次的不可变身份；登记时间与退出证据不参与身份。 */
  public Long executionId() {
    return identity.executionId();
  }

  public Long threadId() {
    return identity.threadId();
  }

  public Long turnStartEntryId() {
    return identity.turnStartEntryId();
  }

  public Long invocationId() {
    return identity.invocationId();
  }

  public int attempt() {
    return identity.attempt();
  }

  public UUID ownerLeaseToken() {
    return identity.ownerLeaseToken();
  }

  public ExecutionExitKind kind() {
    return identity.kind();
  }

  public Long parentExecutionId() {
    return identity.parentExecutionId();
  }

  public EnvironmentId environmentId() {
    return identity.environmentId();
  }

  public String capability() {
    return identity.capability();
  }

  /** 远端事实只能挂在同 Thread / invocation / attempt / lease 的 TOOL、DRIVER 或 LOCAL_EXECUTION 代次下。 */
  public void requireRemoteParent(ExecutionExitFact parent) {
    Objects.requireNonNull(parent, "parent");
    if (identity.kind() != ExecutionExitKind.REMOTE) {
      throw new IllegalArgumentException("only a remote execution has a parent");
    }
    if ((parent.identity.kind() != ExecutionExitKind.TOOL
            && parent.identity.kind() != ExecutionExitKind.DRIVER
            && parent.identity.kind() != ExecutionExitKind.LOCAL_EXECUTION)
        || !parent.identity.executionId().equals(identity.parentExecutionId())
        || !parent.identity.threadId().equals(identity.threadId())
        || !parent.identity.invocationId().equals(identity.invocationId())
        || parent.identity.attempt() != identity.attempt()
        || !parent.identity.ownerLeaseToken().equals(identity.ownerLeaseToken())
        || !Objects.equals(parent.identity.turnStartEntryId(), identity.turnStartEntryId())) {
      throw new IllegalArgumentException(
          "remote execution parent must be the same generation's TOOL, DRIVER or LOCAL_EXECUTION execution");
    }
  }

  /** 幂等放弃：相同放弃返回自身；真实确认后的放弃是冲突，不能把退出改写成放弃。 */
  public ExecutionExitFact abandon(Instant at) {
    Instant abandoned = MillisecondTime.requireMillisecondPrecision(at);
    Objects.requireNonNull(abandoned, "abandonedAt");
    if (state == ExecutionExitState.ABANDONED) {
      return this;
    }
    if (state.confirmed()) {
      throw new IllegalArgumentException(
          "execution " + identity.executionId() + " is already confirmed as " + state);
    }
    if (state != ExecutionExitState.UNCONFIRMED) {
      throw new IllegalArgumentException(
          "execution " + identity.executionId() + " cannot be abandoned from " + state);
    }
    return new ExecutionExitFact(
        identity, ExecutionExitState.ABANDONED, registeredAt, null, abandoned, accessRevokedAt);
  }

  /** Mark this unconfirmed generation as access-revoked without changing its exit evidence. */
  public ExecutionExitFact markAccessRevoked(Instant at) {
    Instant revoked = MillisecondTime.requireMillisecondPrecision(at);
    Objects.requireNonNull(revoked, "accessRevokedAt");
    if (accessRevokedAt != null) {
      return this;
    }
    if (state.confirmed()) {
      throw new IllegalArgumentException(
          "execution " + identity.executionId() + " cannot be marked access-revoked from " + state);
    }
    return new ExecutionExitFact(identity, state, registeredAt, confirmedAt, abandonedAt, revoked);
  }

  /**
   * 幂等确认：相同真实证据返回自身；已确认后的另一种真实证据是冲突，不能把一种退出改写成另一种。
   *
   * <p>ABANDONED 不是真实退出，可以被真实证据取代；取代后保留原放弃时刻。
   */
  public ExecutionExitFact confirm(ExecutionExitState next, Instant at) {
    Objects.requireNonNull(next, "next");
    if (next == ExecutionExitState.UNCONFIRMED || next == ExecutionExitState.ABANDONED) {
      throw new IllegalArgumentException("confirmation requires real exit evidence");
    }
    Instant confirmed = MillisecondTime.requireMillisecondPrecision(at);
    Objects.requireNonNull(confirmed, "confirmedAt");
    if (state == next) {
      return this;
    }
    if (state.confirmed()) {
      throw new IllegalArgumentException(
          "execution " + identity.executionId() + " is already confirmed as " + state);
    }
    return new ExecutionExitFact(
        identity, next, registeredAt, confirmed, abandonedAt, accessRevokedAt);
  }
}
