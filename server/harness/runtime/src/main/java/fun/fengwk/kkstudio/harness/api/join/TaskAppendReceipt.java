package fun.fengwk.kkstudio.harness.api.join;

import java.util.UUID;

/** A durable append is owned by the original Job, including after that Job has finished. */
public record TaskAppendReceipt(UUID jobId, UUID threadId, UUID sessionId, boolean replayed) {}
