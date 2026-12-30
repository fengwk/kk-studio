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
  String WORKSPACE_CLEANUP_UNCONFIRMED = "WORKSPACE_CLEANUP_UNCONFIRMED";
  String WORKSPACE_CONFLICT = "WORKSPACE_CONFLICT";
  String WORKSPACE_UNSAFE_CONTENT = "WORKSPACE_UNSAFE_CONTENT";
  String WORKSPACE_TOO_LARGE = "WORKSPACE_TOO_LARGE";
  String WORKSPACE_GIT_UNAVAILABLE = "WORKSPACE_GIT_UNAVAILABLE";
  String WORKSPACE_UNAVAILABLE = "WORKSPACE_UNAVAILABLE";
  String WORKSPACE_REBUILD_TICKET = "WORKSPACE_REBUILD_TICKET";

  /** Maximum raw bytes returned by one read; keeps base64 JSON inside the 1 MiB details limit. */
  int MAX_READ_BYTES = 512 * 1024;

  int MAX_DIFF_CHANGES = 20_000;

  record Target(HostStamp host, Long sessionId, Long threadId) {}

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

  /**
   * Pins live files for replay without publishing to the branch or modifying the worktree or index.
   */
  String captureReadOnly(Target target, UUID operationId);

  /**
   * Issues a fresh random one-shot rebuild ticket on the target host; replaces prior tickets for
   * that target only.
   */
  UUID armRebuild(Target target);

  /**
   * Consumes ticket on the target host before running rebuild rechecks; old or replayed tickets are
   * rejected.
   */
  String rebuild(Target target, UUID ticket);

  /**
   * Revokes pending tickets for target on the same host session lock and waits out any in-flight
   * rebuild; success proves pre-fence tickets can no longer rebuild.
   */
  void fenceRebuild(Target target);

  /** Only for confirmed MANAGED deletions. Retry with the same IDs after a failed recheck. */
  void deleteManaged(Target target, boolean lastSession);

  @Nullable String mergeBase(HostStamp host, Long sessionId, String source, String target);

  List<Change> diff(HostStamp host, Long sessionId, String from, String to);

  byte[] read(HostStamp host, Long sessionId, String commit, String path, int maxBytes);
}
