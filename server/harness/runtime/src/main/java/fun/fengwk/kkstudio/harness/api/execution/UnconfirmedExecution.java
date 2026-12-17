package fun.fengwk.kkstudio.harness.api.execution;

import java.time.Instant;
import java.util.UUID;

/** Snapshot of an unconfirmed exit. Turn and Actor are absent without a frozen turn identity. */
public record UnconfirmedExecution(
    UUID executionId,
    ExecutionExitKind kind,
    Instant registeredAt,
    UUID turnId,
    UUID actorId,
    long expectedVersion) {}
