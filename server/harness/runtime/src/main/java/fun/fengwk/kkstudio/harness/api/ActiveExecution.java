package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.util.UUID;

/** Frozen identity of a live Builtin shell or Local turn, before product authorization. */
public record ActiveExecution(
    TurnIdentity turn, UUID sessionId, UUID rootThreadId, EnvironmentId environmentId) {}
