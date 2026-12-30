package fun.fengwk.kkstudio.platform.harness.access;

import java.util.Optional;

/** Read-only placement of public roots. Callers check membership and asset grants separately. */
public interface ThreadWorkspaces {
  record Directory(Long sessionId, Long environmentId, WorkspaceMode mode, String cwd) {}

  Optional<Directory> find(Long rootThreadId);
}
