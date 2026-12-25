package fun.fengwk.kkstudio.platform.orchestration;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Runtime tree/session 深删除与 Session blob 引用释放的协调契约。 */
class SessionDeletionOrchestratorTest {

  private ObjectProvider<HarnessRuntime> runtimes;
  private HarnessRuntime runtime;
  private SessionBlobRefManager refManager;
  private StorageBlobManager blobManager;
  private SessionDeletionOrchestrator service;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    runtimes = mock(ObjectProvider.class);
    runtime = mock(HarnessRuntime.class);
    refManager = mock(SessionBlobRefManager.class);
    blobManager = mock(StorageBlobManager.class);
    when(runtimes.getIfAvailable()).thenReturn(runtime);
    service = new SessionDeletionOrchestrator(runtimes, refManager, blobManager);
  }

  /** 一次深删可释放多个 Session 的引用：必须先一次锁定全部 Blob，再逐 Session 释放。 */
  @Test
  void deleteSessionUsesRuntimeDeletionCallbacks() {
    UUID sessionId = UUID.randomUUID();
    UUID childId = UUID.randomUUID();
    UUID ownBlob = UUID.randomUUID();
    UUID sharedBlob = UUID.randomUUID();
    when(refManager.listBlobIds(sessionId)).thenReturn(List.of(ownBlob, sharedBlob));
    when(refManager.listBlobIds(childId)).thenReturn(List.of(sharedBlob));
    service.deleteSession(sessionId, ignored -> {});

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Consumer<List<UUID>>> relations = ArgumentCaptor.forClass(Consumer.class);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Consumer<List<UUID>>> refs = ArgumentCaptor.forClass(Consumer.class);
    verify(runtime).deleteSessions(eq(List.of(sessionId)), relations.capture(), refs.capture());
    relations.getValue().accept(List.of(sessionId));
    refs.getValue().accept(List.of(sessionId, childId));

    InOrder order = inOrder(blobManager, refManager);
    order.verify(blobManager).lockBlobs(Set.of(ownBlob, sharedBlob));
    order.verify(refManager).releaseRef(sessionId, ownBlob);
    order.verify(refManager).releaseRef(sessionId, sharedBlob);
    order.verify(refManager).releaseRef(childId, sharedBlob);
  }
}
