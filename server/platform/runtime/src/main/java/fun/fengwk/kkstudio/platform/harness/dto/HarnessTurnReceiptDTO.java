package fun.fengwk.kkstudio.platform.harness.dto;

/** Coordinates of the durable accepted input; replay returns the same receipt. */
public record HarnessTurnReceiptDTO(
    String sessionId, String threadId, long commandSequence, String controlId) {}
