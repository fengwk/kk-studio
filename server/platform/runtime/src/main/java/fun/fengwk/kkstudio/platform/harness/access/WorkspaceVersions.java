package fun.fengwk.kkstudio.platform.harness.access;

import org.jspecify.annotations.Nullable;

import java.util.Optional;
import java.util.UUID;

/** Managed workspace commits associated with public TURN_END entries. */
public interface WorkspaceVersions {
  String REASON_PLACEMENT_UNAVAILABLE = "WORKSPACE_PLACEMENT_UNAVAILABLE";
  String REASON_EXISTING_WORKSPACE = "EXISTING_WORKSPACE";
  String REASON_LOCAL_BOUNDARY = "LOCAL_BOUNDARY_UNPROVABLE";
  String REASON_NON_MODEL_CONTROL = "NON_MODEL_CONTROL";
  String REASON_NORMALIZATION_CUT = "NORMALIZATION_CUT";
  String REASON_CONCURRENT_WRITE = "CONCURRENT_WRITE_UNRELIABLE";
  String REASON_HOST_DISCONNECTED = "HOST_DISCONNECTED";
  String REASON_HOST_ROUTE_STALE = "HOST_ROUTE_STALE";
  String REASON_HOST_WORKSPACE_UNAVAILABLE = "HOST_WORKSPACE_UNAVAILABLE";
  String REASON_SNAPSHOT_FAILED = "SNAPSHOT_FAILED";

  /** One consistent read of a checkpoint row; absent only when no row is recorded. */
  record Snapshot(@Nullable String commitId, @Nullable String missingReason) {
    public Snapshot {
      if (commitId != null && missingReason != null) {
        throw new IllegalArgumentException("commitId and missingReason are mutually exclusive");
      }
    }

    public boolean pending() {
      return commitId == null && missingReason == null;
    }
  }

  /** Reads commit and missing reason in a single database query for branch callers needing both. */
  Optional<Snapshot> findSnapshot(UUID sessionId, UUID turnEndEntryId);

  /**
   * Commit captured exactly for this turn end; empty while pending, when unavailable or unrecorded.
   */
  default Optional<String> findCommit(UUID sessionId, UUID turnEndEntryId) {
    return findSnapshot(sessionId, turnEndEntryId).map(Snapshot::commitId);
  }

  /** Explicit reason why no reliable commit is available; empty while capture is still pending. */
  default Optional<String> findMissingReason(UUID sessionId, UUID turnEndEntryId) {
    return findSnapshot(sessionId, turnEndEntryId).map(Snapshot::missingReason);
  }

  /** Whether an unresolved capture is still pending for the public root Thread's workspace. */
  boolean isPending(UUID threadId);
}
