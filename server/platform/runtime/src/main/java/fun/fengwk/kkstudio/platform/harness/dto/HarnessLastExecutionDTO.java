package fun.fengwk.kkstudio.platform.harness.dto;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;

import java.time.Instant;

/** Authenticated actor's latest closed execution step, exposed only after thread convergence. */
public record HarnessLastExecutionDTO(
    /** Stable execution identity from TURN_START. */
    String turnId,
    /** Unique TURN_END entry identity; changes when the same execution resumes and ends again. */
    String endEntryId,
    /** Recorded terminal outcome; never inferred from thread visibility or disappearance. */
    TurnEndOutcome outcome,
    /** TURN_END creation time. */
    Instant endedAt) {}
