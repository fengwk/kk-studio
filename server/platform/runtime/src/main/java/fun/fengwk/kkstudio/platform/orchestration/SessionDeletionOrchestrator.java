package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime.BranchDeletionScope;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime.DeletionScope;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Coordinates deep Session deletion and releases Session blob references in the same transaction.
 */
@Service
public class SessionDeletionOrchestrator {

  private final HarnessRuntime runtime;
  private final SessionBlobRefManager refManager;
  private final StorageBlobManager blobManager;

  public SessionDeletionOrchestrator(
      HarnessRuntime runtime, SessionBlobRefManager refManager, StorageBlobManager blobManager) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.refManager = Objects.requireNonNull(refManager, "refManager");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
  }

  /** 调用方在同一事务中先锁放置，再在回调内核对名称与占用、清理产品关系。 */
  @Transactional
  public void deleteBranch(
      Long sessionId, Long threadId, Consumer<BranchDeletionScope> beforeDelete) {
    runtime.deleteBranch(sessionId, threadId, beforeDelete, this::releaseSessionBlobRefs);
  }

  @Transactional
  public void deleteConfirmedSession(
      Long sessionId, Consumer<DeletionScope> confirm, Consumer<List<Long>> removePlacement) {
    runtime.deleteSession(sessionId, confirm, removePlacement, this::releaseSessionBlobRefs);
  }

  /** 先锁定整批 Session 引用的全部 Blob，再逐行 release 并删除 session_blob_ref，先于 Session 删除。 */
  private void releaseSessionBlobRefs(List<Long> sessionIds) {
    Map<Long, List<Long>> blobIdsBySession = new LinkedHashMap<>();
    for (Long sessionId : sessionIds) {
      blobIdsBySession.put(sessionId, refManager.listBlobIds(sessionId));
    }
    blobManager.lockBlobs(
        blobIdsBySession.values().stream().flatMap(List::stream).collect(Collectors.toSet()));
    blobIdsBySession.forEach(
        (sessionId, blobIds) ->
            blobIds.forEach(blobId -> refManager.releaseRef(sessionId, blobId)));
  }
}
