package fun.fengwk.kkstudio.harness.api;

/** Stable receipt: the thread and sequence identify the accepted input, not a live projection. */
public record TurnReceipt(Long sessionId, Long threadId, long commandSequence, Long controlId) {}
