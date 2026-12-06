package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Coordinates deep Session deletion and releases Session blob references in the same transaction.
 */
@Service
public class SessionDeletionOrchestrator {

  private final ObjectProvider<HarnessRuntime> runtimes;
  private final SessionBlobRefManager refManager;

  public SessionDeletionOrchestrator(
      ObjectProvider<HarnessRuntime> runtimes, SessionBlobRefManager refManager) {
    this.runtimes = Objects.requireNonNull(runtimes, "runtimes");
    this.refManager = Objects.requireNonNull(refManager, "refManager");
  }

  @Transactional
  public void deleteSession(UUID sessionId, Consumer<List<UUID>> removePlacement) {
    requireRuntime()
        .deleteSessions(
            List.of(sessionId), removePlacement, ids -> ids.forEach(this::releaseSessionBlobRefs));
  }

  /** release Session 级 blob 引用（ref_count 对账 + 删除 session_blob_ref 行），先于 Session 删除。 */
  private void releaseSessionBlobRefs(UUID sessionId) {
    for (UUID blobId : refManager.listBlobIds(sessionId)) {
      refManager.releaseRef(sessionId, blobId);
    }
  }

  private HarnessRuntime requireRuntime() {
    HarnessRuntime runtime = runtimes.getIfAvailable();
    if (runtime == null) {
      throw new IllegalStateException(
          "harness runtime is not available; cannot deep delete owner sessions");
    }
    return runtime;
  }
}
