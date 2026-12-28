package fun.fengwk.kkstudio.harness.api;

import java.util.UUID;

/** Stable receipt: the thread and sequence identify the accepted input, not a live projection. */
public record TurnReceipt(UUID sessionId, UUID threadId, long commandSequence, UUID controlId) {}
