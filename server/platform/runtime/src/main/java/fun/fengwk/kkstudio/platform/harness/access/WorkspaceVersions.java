package fun.fengwk.kkstudio.platform.harness.access;

import java.util.Optional;
import java.util.UUID;

/**
 * Managed workspace commits and checkpoint progress associated with public Threads and turn ends.
 */
public interface WorkspaceVersions {
  String REASON_PLACEMENT_UNAVAILABLE = "WORKSPACE_PLACEMENT_UNAVAILABLE";
  String REASON_EXISTING_WORKSPACE = "EXISTING_WORKSPACE";
  String REASON_LOCAL_BOUNDARY = "LOCAL_BOUNDARY_UNPROVABLE";
  String REASON_NON_MODEL_CONTROL = "NON_MODEL_CONTROL";
  String REASON_NORMALIZATION_CUT = "NORMALIZATION_CUT";
  String REASON_BOUNDARY_SUPERSEDED = "BOUNDARY_SUPERSEDED";
  String REASON_CONCURRENT_WRITE = "CONCURRENT_WRITE_UNRELIABLE";
  String REASON_HOST_DISCONNECTED = "HOST_DISCONNECTED";
  String REASON_HOST_ROUTE_STALE = "HOST_ROUTE_STALE";
  String REASON_HOST_WORKSPACE_UNAVAILABLE = "HOST_WORKSPACE_UNAVAILABLE";
  String REASON_SNAPSHOT_FAILED = "SNAPSHOT_FAILED";

  /** Commit captured exactly for this turn end; empty while pending or when unavailable. */
  Optional<String> findCommit(UUID sessionId, UUID turnEndEntryId);

  /** Explicit reason why no reliable commit is available; empty while capture is still pending. */
  Optional<String> findMissingReason(UUID sessionId, UUID turnEndEntryId);

  /** Whether a public root Thread still has an unresolved workspace checkpoint capture. */
  boolean isPending(UUID threadId);
}
