package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime.BranchDeletionScope;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime.DeletionScope;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** Runtime tree/session 深删除与 Session blob 引用释放的协调契约。 */
class SessionDeletionOrchestratorTest {

  private HarnessRuntime runtime;
  private SessionBlobRefManager refManager;
  private StorageBlobManager blobManager;
  private SessionDeletionOrchestrator service;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {

    runtime = mock(HarnessRuntime.class);
    refManager = mock(SessionBlobRefManager.class);
    blobManager = mock(StorageBlobManager.class);

    service = new SessionDeletionOrchestrator(runtime, refManager, blobManager);
  }

  @Test
  void branchOnlyReleasesReferencesOfRemovedSessions() {
    Long session = nextId();
    Long thread = nextId();
    Long child = nextId();
    Long blob = nextId();
    when(refManager.listBlobIds(child)).thenReturn(List.of(blob));
    Consumer<BranchDeletionScope> confirm = ignored -> {};
    service.deleteBranch(session, thread, confirm);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Consumer<List<Long>>> refs = ArgumentCaptor.forClass(Consumer.class);
    verify(runtime).deleteBranch(eq(session), eq(thread), eq(confirm), refs.capture());
    refs.getValue().accept(List.of(child));
    InOrder order = inOrder(blobManager, refManager);
    order.verify(refManager).listBlobIds(child);
    order.verify(blobManager).lockBlobs(Set.of(blob));
    order.verify(refManager).releaseRef(child, blob);
    order.verifyNoMoreInteractions();
  }

  /** 一次深删可释放多个 Session 的引用：必须先一次锁定全部 Blob，再逐 Session 释放。 */
  @Test
  void deleteSessionUsesRuntimeDeletionCallbacks() {
    Long sessionId = nextId();
    Long childId = nextId();
    Long ownBlob = nextId();
    Long sharedBlob = nextId();
    when(refManager.listBlobIds(sessionId)).thenReturn(List.of(ownBlob, sharedBlob));
    when(refManager.listBlobIds(childId)).thenReturn(List.of(sharedBlob));
    Consumer<DeletionScope> confirm = ignored -> {};
    service.deleteConfirmedSession(sessionId, confirm, ignored -> {});

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Consumer<List<Long>>> relations = ArgumentCaptor.forClass(Consumer.class);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Consumer<List<Long>>> refs = ArgumentCaptor.forClass(Consumer.class);
    verify(runtime).deleteSession(eq(sessionId), eq(confirm), relations.capture(), refs.capture());
    relations.getValue().accept(List.of(sessionId));
    refs.getValue().accept(List.of(sessionId, childId));

    InOrder order = inOrder(blobManager, refManager);
    order.verify(blobManager).lockBlobs(Set.of(ownBlob, sharedBlob));
    order.verify(refManager).releaseRef(sessionId, ownBlob);
    order.verify(refManager).releaseRef(sessionId, sharedBlob);
    order.verify(refManager).releaseRef(childId, sharedBlob);
  }
}
