package fun.fengwk.kkstudio.platform.harness.access;

import java.util.Optional;
import java.util.UUID;

/** Resolves immutable managed-file commits associated with historical turn-end entries. */
public interface WorkspaceVersions {
  Optional<String> findCommit(UUID sessionId, UUID turnEndEntryId);
}
