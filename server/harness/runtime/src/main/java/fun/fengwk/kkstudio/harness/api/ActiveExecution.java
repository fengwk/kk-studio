package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

/** Frozen identity of a live Builtin shell or Local turn, before product authorization. */
public record ActiveExecution(
    TurnIdentity turn, Long sessionId, Long rootThreadId, EnvironmentId environmentId) {}
