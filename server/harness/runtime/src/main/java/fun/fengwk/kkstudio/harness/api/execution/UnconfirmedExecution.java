package fun.fengwk.kkstudio.harness.api.execution;

import java.time.Instant;

/**
 * Snapshot of an unconfirmed exit. Control target and actor are absent without a frozen identity.
 */
public record UnconfirmedExecution(
    Long executionId,
    ExecutionExitKind kind,
    Instant registeredAt,
    Long controlId,
    Long actorId,
    long expectedVersion) {}
