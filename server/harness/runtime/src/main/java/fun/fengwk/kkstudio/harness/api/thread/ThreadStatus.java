package fun.fengwk.kkstudio.harness.api.thread;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;

/** Current Thread metadata, execution status and active turn, without a history slice. */
public record ThreadStatus(
    ThreadState thread, ThreadRuntimeStatus runtimeStatus, @Nullable TurnIdentity activeTurn) {}
