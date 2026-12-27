package fun.fengwk.kkstudio.platform.harness.access;

import java.util.Optional;
import java.util.UUID;

/** Read-only placement of public roots. Callers check membership and asset grants separately. */
public interface ThreadWorkspaces {
  record Directory(UUID sessionId, UUID environmentId, WorkspaceMode mode, String cwd) {}

  Optional<Directory> find(UUID rootThreadId);
}
