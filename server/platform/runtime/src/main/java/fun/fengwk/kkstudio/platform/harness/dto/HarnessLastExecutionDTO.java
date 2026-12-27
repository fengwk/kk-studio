package fun.fengwk.kkstudio.platform.harness.dto;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;

import java.time.Instant;

/**
 * Authenticated actor's latest closed Turn result on the Thread, independent of Thread runtime
 * status.
 */
public record HarnessLastExecutionDTO(
    /**
     * TURN_START Entry identity; identifies this Turn rather than the multi-step execution
     * identity.
     */
    String turnStartEntryId,
    /** Unique TURN_END Entry identity closing this Turn. */
    String endEntryId,
    /** Recorded terminal outcome; never inferred from thread visibility or disappearance. */
    TurnEndOutcome outcome,
    /** TURN_END creation time. */
    Instant endedAt) {}
