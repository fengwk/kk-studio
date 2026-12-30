package fun.fengwk.kkstudio.platform.pluginhost.resource;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceUnavailableException;

import java.util.LinkedHashSet;
import java.util.Set;

/** Thread-bound authorization and staged-output ledger for one synchronous plugin execution. */
public final class PluginResourceScope implements AutoCloseable {

  private static final ThreadLocal<PluginResourceScope> CURRENT = new ThreadLocal<>();

  private final Long sessionId;
  private final Set<Long> inputUploadIds;
  private final Set<Long> stagedOutputIds = new LinkedHashSet<>();
  private boolean closed;

  private PluginResourceScope(Long sessionId, Set<Long> inputUploadIds) {
    this.sessionId = sessionId;
    this.inputUploadIds = Set.copyOf(inputUploadIds);
  }

  /** Begin the resource authorization window around a synchronous plugin call. */
  public static PluginResourceScope enter(Long sessionId, Set<Long> inputUploadIds) {
    DecimalLongs.requirePositive(sessionId, "sessionId");
    if (CURRENT.get() != null) {
      throw new IllegalStateException("a plugin resource scope is already active on this thread");
    }
    PluginResourceScope scope = new PluginResourceScope(sessionId, inputUploadIds);
    CURRENT.set(scope);
    return scope;
  }

  static boolean isVerifiedInput(Long sessionId, Long uploadId) {
    PluginResourceScope scope = CURRENT.get();
    if (scope == null) {
      return false;
    }
    if (!scope.sessionId.equals(sessionId)) {
      throw new PluginResourceUnavailableException(
          "plugin execution cannot access resources for another session");
    }
    return uploadId != null && scope.inputUploadIds.contains(uploadId);
  }

  static void recordStagedOutput(Long uploadId) {
    PluginResourceScope scope = CURRENT.get();
    if (scope != null) {
      scope.ensureOpen();
      scope.stagedOutputIds.add(uploadId);
    }
  }

  static PluginResourceScope requireCurrent(Long sessionId) {
    PluginResourceScope scope = CURRENT.get();
    if (scope == null || !scope.sessionId.equals(sessionId) || scope.closed) {
      throw new IllegalStateException("plugin resource scope is not active for this session");
    }
    return scope;
  }

  boolean recordedStagedOutput(Long uploadId) {
    return stagedOutputIds.contains(uploadId);
  }

  /** A snapshot used by orchestration to request cleanup after a failed plugin call. */
  public synchronized Set<Long> stagedOutputIds() {
    return Set.copyOf(stagedOutputIds);
  }

  private void ensureOpen() {
    if (closed || CURRENT.get() != this) {
      throw new IllegalStateException("plugin resource scope is closed");
    }
  }

  @Override
  public void close() {
    ensureOpen();
    closed = true;
    CURRENT.remove();
  }
}
