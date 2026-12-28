package fun.fengwk.kkstudio.harness.api.execution;

import java.time.Instant;
import java.util.UUID;

/**
 * Snapshot of an unconfirmed exit. Control target and actor are absent without a frozen identity.
 */
public record UnconfirmedExecution(
    UUID executionId,
    ExecutionExitKind kind,
    Instant registeredAt,
    UUID controlId,
    UUID actorId,
    long expectedVersion) {}
