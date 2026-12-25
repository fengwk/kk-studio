package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Coordinates deep Session deletion and releases Session blob references in the same transaction.
 */
@Service
public class SessionDeletionOrchestrator {

  private final ObjectProvider<HarnessRuntime> runtimes;
  private final SessionBlobRefManager refManager;
  private final StorageBlobManager blobManager;

  public SessionDeletionOrchestrator(
      ObjectProvider<HarnessRuntime> runtimes,
      SessionBlobRefManager refManager,
      StorageBlobManager blobManager) {
    this.runtimes = Objects.requireNonNull(runtimes, "runtimes");
    this.refManager = Objects.requireNonNull(refManager, "refManager");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
  }

  @Transactional
  public void deleteSession(UUID sessionId, Consumer<List<UUID>> removePlacement) {
    requireRuntime()
        .deleteSessions(List.of(sessionId), removePlacement, this::releaseSessionBlobRefs);
  }

  /** 先锁定整批 Session 引用的全部 Blob，再逐行 release 并删除 session_blob_ref，先于 Session 删除。 */
  private void releaseSessionBlobRefs(List<UUID> sessionIds) {
    Map<UUID, List<UUID>> blobIdsBySession = new LinkedHashMap<>();
    for (UUID sessionId : sessionIds) {
      blobIdsBySession.put(sessionId, refManager.listBlobIds(sessionId));
    }
    blobManager.lockBlobs(
        blobIdsBySession.values().stream().flatMap(List::stream).collect(Collectors.toSet()));
    blobIdsBySession.forEach(
        (sessionId, blobIds) ->
            blobIds.forEach(blobId -> refManager.releaseRef(sessionId, blobId)));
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
