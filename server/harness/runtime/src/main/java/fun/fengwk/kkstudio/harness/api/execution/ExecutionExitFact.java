package fun.fengwk.kkstudio.harness.api.execution;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 一次具体执行代次的不可变身份、退出证据与正交的访问资格撤销标记。
 *
 * <p>身份在登记后不可更换。逻辑 Invocation 被删除、Work 被 Stop 清掉，都不改变这一行；旧代确认也不能确认新代。
 */
public record ExecutionExitFact(
    UUID executionId,
    UUID threadId,
    UUID turnStartEntryId,
    UUID invocationId,
    int attempt,
    UUID ownerLeaseToken,
    ExecutionExitKind kind,
    UUID parentExecutionId,
    EnvironmentId environmentId,
    ExecutionExitState state,
    Instant registeredAt,
    Instant confirmedAt,
    Instant abandonedAt,
    Instant accessRevokedAt,
    String capability) {

  /** Fact for an execution which does not use the capability Invocation journal. */
  public ExecutionExitFact(
      UUID executionId,
      UUID threadId,
      UUID turnStartEntryId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      UUID parentExecutionId,
      EnvironmentId environmentId,
      ExecutionExitState state,
      Instant registeredAt,
      Instant confirmedAt,
      Instant abandonedAt,
      Instant accessRevokedAt) {
    this(
        executionId,
        threadId,
        turnStartEntryId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        state,
        registeredAt,
        confirmedAt,
        abandonedAt,
        accessRevokedAt,
        null);
  }

  /** Constructor preserving the pre-revocation-marker fact shape. */
  public ExecutionExitFact(
      UUID executionId,
      UUID threadId,
      UUID turnStartEntryId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      UUID parentExecutionId,
      EnvironmentId environmentId,
      ExecutionExitState state,
      Instant registeredAt,
      Instant confirmedAt,
      Instant abandonedAt) {
    this(
        executionId,
        threadId,
        turnStartEntryId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        state,
        registeredAt,
        confirmedAt,
        abandonedAt,
        null);
  }

  /** Convenience constructor for trusted synthetic or unattributed facts. */
  public ExecutionExitFact(
      UUID executionId,
      UUID threadId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      UUID parentExecutionId,
      EnvironmentId environmentId,
      ExecutionExitState state,
      Instant registeredAt,
      Instant confirmedAt,
      Instant abandonedAt) {
    this(
        executionId,
        threadId,
        null,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        state,
        registeredAt,
        confirmedAt,
        abandonedAt,
        null);
  }

  public ExecutionExitFact {
    executionId = Objects.requireNonNull(executionId, "executionId");
    threadId = Objects.requireNonNull(threadId, "threadId");
    invocationId = Objects.requireNonNull(invocationId, "invocationId");
    if (attempt < 1) {
      throw new IllegalArgumentException("attempt must be positive");
    }
    ownerLeaseToken = requireLeaseToken(ownerLeaseToken);
    kind = Objects.requireNonNull(kind, "kind");
    if (kind == ExecutionExitKind.REMOTE) {
      parentExecutionId = Objects.requireNonNull(parentExecutionId, "parentExecutionId");
      if (parentExecutionId.equals(executionId)) {
        throw new IllegalArgumentException("remote execution cannot parent itself");
      }
      environmentId = Objects.requireNonNull(environmentId, "environmentId");
    } else {
      if (parentExecutionId != null) {
        throw new IllegalArgumentException("only a remote execution has a parent execution");
      }
      if (kind == ExecutionExitKind.LOCAL_TURN || kind == ExecutionExitKind.JOB) {
        environmentId = Objects.requireNonNull(environmentId, "environmentId");
      } else if (environmentId != null) {
        throw new IllegalArgumentException("a Studio execution cannot have an environment id");
      }
    }
    if (capability != null) {
      if (kind != ExecutionExitKind.REMOTE && kind != ExecutionExitKind.JOB) {
        throw new IllegalArgumentException(
            "only a remote or job execution can have an invocation capability");
      }
      new EnvironmentCapabilityId(capability);
    }
    state = Objects.requireNonNull(state, "state");
    boolean external =
        kind == ExecutionExitKind.REMOTE
            || kind == ExecutionExitKind.LOCAL_TURN
            || kind == ExecutionExitKind.JOB;
    if (state == ExecutionExitState.REMOTE_ACKNOWLEDGED && !external) {
      throw new IllegalArgumentException("only a remote execution can be remote-acknowledged");
    }
    if (external
        && (state == ExecutionExitState.STUDIO_EXITED
            || state == ExecutionExitState.OWNER_EXITED)) {
      throw new IllegalArgumentException("a Studio owner exit cannot settle an external execution");
    }
    registeredAt = MillisecondTime.requireMillisecondPrecision(registeredAt);
    confirmedAt = MillisecondTime.requireMillisecondPrecision(confirmedAt);
    abandonedAt = MillisecondTime.requireMillisecondPrecision(abandonedAt);
    accessRevokedAt = MillisecondTime.requireMillisecondPrecision(accessRevokedAt);
    Objects.requireNonNull(registeredAt, "registeredAt");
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

  /** 身份字段与另一事实相同。登记时间与退出证据不参与身份。 */
  public boolean sameIdentity(ExecutionExitFact other) {
    return other != null
        && executionId.equals(other.executionId)
        && threadId.equals(other.threadId)
        && Objects.equals(turnStartEntryId, other.turnStartEntryId)
        && invocationId.equals(other.invocationId)
        && attempt == other.attempt
        && ownerLeaseToken.equals(other.ownerLeaseToken)
        && kind == other.kind
        && Objects.equals(parentExecutionId, other.parentExecutionId)
        && Objects.equals(environmentId, other.environmentId)
        && Objects.equals(capability, other.capability);
  }

  /** 远端事实只能挂在同 Thread / invocation / attempt / lease 的 TOOL、DRIVER 或 LOCAL_TURN 代次下。 */
  public void requireRemoteParent(ExecutionExitFact parent) {
    Objects.requireNonNull(parent, "parent");
    if (kind != ExecutionExitKind.REMOTE) {
      throw new IllegalArgumentException("only a remote execution has a parent");
    }
    if ((parent.kind() != ExecutionExitKind.TOOL
            && parent.kind() != ExecutionExitKind.DRIVER
            && parent.kind() != ExecutionExitKind.LOCAL_TURN)
        || !parent.executionId().equals(parentExecutionId)
        || !parent.threadId().equals(threadId)
        || !parent.invocationId().equals(invocationId)
        || parent.attempt() != attempt
        || !parent.ownerLeaseToken().equals(ownerLeaseToken)
        || !Objects.equals(parent.turnStartEntryId(), turnStartEntryId)) {
      throw new IllegalArgumentException(
          "remote execution parent must be the same generation's TOOL, DRIVER or LOCAL_TURN execution");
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
          "execution " + executionId + " is already confirmed as " + state);
    }
    if (state != ExecutionExitState.UNCONFIRMED) {
      throw new IllegalArgumentException(
          "execution " + executionId + " cannot be abandoned from " + state);
    }
    return new ExecutionExitFact(
        executionId,
        threadId,
        turnStartEntryId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        ExecutionExitState.ABANDONED,
        registeredAt,
        null,
        abandoned,
        accessRevokedAt,
        capability);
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
          "execution " + executionId + " cannot be marked access-revoked from " + state);
    }
    return new ExecutionExitFact(
        executionId,
        threadId,
        turnStartEntryId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        state,
        registeredAt,
        confirmedAt,
        abandonedAt,
        revoked,
        capability);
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
          "execution " + executionId + " is already confirmed as " + state);
    }
    return new ExecutionExitFact(
        executionId,
        threadId,
        turnStartEntryId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        next,
        registeredAt,
        confirmed,
        abandonedAt,
        accessRevokedAt,
        capability);
  }

  private static UUID requireLeaseToken(UUID token) {
    return Objects.requireNonNull(token, "ownerLeaseToken");
  }
}
