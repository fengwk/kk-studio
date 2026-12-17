package fun.fengwk.kkstudio.platform.pluginhost.resource;

import fun.fengwk.kkstudio.platform.plugin.resource.PluginResourceUnavailableException;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/** Thread-bound authorization and staged-output ledger for one synchronous plugin execution. */
public final class PluginResourceScope implements AutoCloseable {

  private static final ThreadLocal<PluginResourceScope> CURRENT = new ThreadLocal<>();

  private final UUID sessionId;
  private final Set<UUID> inputBlobIds;
  private final Set<UUID> stagedOutputIds = new LinkedHashSet<>();
  private boolean closed;

  private PluginResourceScope(UUID sessionId, Set<UUID> inputBlobIds) {
    this.sessionId = sessionId;
    this.inputBlobIds = Set.copyOf(inputBlobIds);
  }

  /** Begin the resource authorization window around a synchronous plugin call. */
  public static PluginResourceScope enter(UUID sessionId, Set<UUID> inputBlobIds) {
    if (sessionId == null) {
      throw new IllegalArgumentException("sessionId must not be null");
    }
    if (CURRENT.get() != null) {
      throw new IllegalStateException("a plugin resource scope is already active on this thread");
    }
    PluginResourceScope scope = new PluginResourceScope(sessionId, inputBlobIds);
    CURRENT.set(scope);
    return scope;
  }

  static boolean isVerifiedInput(UUID sessionId, UUID blobId) {
    PluginResourceScope scope = CURRENT.get();
    if (scope == null) {
      return false;
    }
    if (!scope.sessionId.equals(sessionId)) {
      throw new PluginResourceUnavailableException(
          "plugin execution cannot access resources for another session");
    }
    return scope.inputBlobIds.contains(blobId);
  }

  static void recordStagedOutput(UUID uploadId) {
    PluginResourceScope scope = CURRENT.get();
    if (scope != null) {
      scope.ensureOpen();
      scope.stagedOutputIds.add(uploadId);
    }
  }

  static PluginResourceScope requireCurrent(UUID sessionId) {
    PluginResourceScope scope = CURRENT.get();
    if (scope == null || !scope.sessionId.equals(sessionId) || scope.closed) {
      throw new IllegalStateException("plugin resource scope is not active for this session");
    }
    return scope;
  }

  boolean recordedStagedOutput(UUID uploadId) {
    return stagedOutputIds.contains(uploadId);
  }

  /** A snapshot used by orchestration to request cleanup after a failed plugin call. */
  public synchronized Set<UUID> stagedOutputIds() {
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
