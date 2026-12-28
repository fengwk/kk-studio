package fun.fengwk.kkstudio.platform.environment.preparation;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Managed files on a specific READY host. Calls perform external I/O outside database locks. */
public interface HostWorkspace {
  Set<String> SAFE_REBUILD_REASONS =
      Set.of(
          "REPOSITORY_CORRUPT",
          "UNSAFE_GIT_CONFIG",
          "WORKTREE_GIT_FILE_MISSING",
          "THREAD_BRANCH_MISSING");

  String WORKSPACE_COMMIT_UNAVAILABLE = "WORKSPACE_COMMIT_UNAVAILABLE";
  String WORKSPACE_MATERIAL_UNAVAILABLE = "WORKSPACE_MATERIAL_UNAVAILABLE";
  String WORKSPACE_REPOSITORY_CORRUPT = "WORKSPACE_REPOSITORY_CORRUPT";
  String WORKSPACE_UNHEALTHY = "WORKSPACE_UNHEALTHY";
  String WORKSPACE_CONFLICT = "WORKSPACE_CONFLICT";
  String WORKSPACE_UNSAFE_CONTENT = "WORKSPACE_UNSAFE_CONTENT";
  String WORKSPACE_TOO_LARGE = "WORKSPACE_TOO_LARGE";
  String WORKSPACE_GIT_UNAVAILABLE = "WORKSPACE_GIT_UNAVAILABLE";
  String WORKSPACE_UNAVAILABLE = "WORKSPACE_UNAVAILABLE";

  /** Maximum raw bytes returned by one read; keeps base64 JSON inside the 1 MiB details limit. */
  int MAX_READ_BYTES = 512 * 1024;

  int MAX_DIFF_CHANGES = 20_000;

  record Target(HostStamp host, UUID sessionId, UUID threadId) {}

  /** Absolute path and exact commit returned by successful preparation. */
  record Checkout(String directory, String commit) {}

  record Status(String directory, @Nullable String commit, @Nullable String unavailableReason) {}

  record Change(String path, String kind) {}

  boolean available(HostStamp host);

  Checkout prepare(Target target);

  Checkout fork(Target target, String commit);

  Status inspect(Target target);

  /** Reusing the same key returns the original commit, even after later writes. */
  String snapshot(Target target, UUID operationId);

  /** Arms one single-use rebuild ticket for the target session on the host. */
  UUID armRebuild(Target target);

  /** Serializes on the host session, fences in-flight rebuild and revokes unused tickets. */
  void fenceRebuild(Target target);

  String rebuild(Target target, UUID ticket);

  @Nullable String mergeBase(HostStamp host, UUID sessionId, String source, String target);

  List<Change> diff(HostStamp host, UUID sessionId, String from, String to);

  byte[] read(HostStamp host, UUID sessionId, String commit, String path, int maxBytes);
}
