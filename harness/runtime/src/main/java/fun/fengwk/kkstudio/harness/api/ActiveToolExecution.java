package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.util.UUID;

/** Frozen identity of a live Builtin shell call, without interpreting product authorization. */
public record ActiveToolExecution(
    TurnIdentity turn, UUID sessionId, UUID rootThreadId, EnvironmentId environmentId) {}
