package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Placement;
import fun.fengwk.kkstudio.workspace.WorkspaceNotifications;
import fun.fengwk.kkstudio.workspace.WorkspaceNotifications.Change;
import fun.fengwk.kkstudio.workspace.WorkspaceNotifications.Resync;
import fun.fengwk.kkstudio.workspace.WorkspaceNotifications.Threads;
import fun.fengwk.kkstudio.workspace.WorkspaceTreeService;
import fun.fengwk.kkstudio.workspace.WorkspaceTreeService.ThreadProjection;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceThreadDTO;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceThreadState;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

class WorkspaceThreadEventPublisherTest {
  private final WorkspaceNotifications workspace = new WorkspaceNotifications();
  private final ResourceAccess access = mock(ResourceAccess.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final WorkspaceTreeService tree = mock(WorkspaceTreeService.class);
  private final UUID space = UUID.randomUUID();
  private final UUID root = UUID.randomUUID();
  private final UUID descendant = UUID.randomUUID();
  private final LinkedBlockingQueue<Change> events = new LinkedBlockingQueue<>();

  @Test
  void preservesSameVersionStateOrderingAndRecoversFromProjectionFailure() throws Exception {
    placeThread(descendant, root, space);
    WorkspaceThreadDTO running = row(WorkspaceThreadState.RUNNING);
    WorkspaceThreadDTO idle = row(WorkspaceThreadState.IDLE);
    when(tree.threadSnapshot(space, root))
        .thenReturn(Optional.of(new ThreadProjection("2", running)))
        .thenReturn(Optional.of(new ThreadProjection("2", idle)))
        .thenThrow(new IllegalStateException());
    workspace.subscribe(space, events::add);

    try (var publisher = new WorkspaceThreadEventPublisher(workspace, access, runtime, tree, 4)) {
      // A private descendant can update a public root twice without advancing its version.
      publisher.onNotification(descendant.toString());
      publisher.onNotification(descendant.toString());
      publisher.onNotification(descendant.toString());

      assertEquals(new Threads("2", running), nextEvent());
      assertEquals(new Threads("2", idle), nextEvent());
      assertInstanceOf(Resync.class, nextEvent());
    }
  }

  @Test
  void overflowReplacesPendingReadsWithResyncAfterTheInFlightProjection() throws Exception {
    placeThread(descendant, root, space);
    WorkspaceThreadDTO running = row(WorkspaceThreadState.RUNNING);
    var projecting = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(tree.threadSnapshot(space, root))
        .thenAnswer(
            ignored -> {
              projecting.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return Optional.of(new ThreadProjection("2", running));
            });
    workspace.subscribe(space, events::add);

    try (var publisher = new WorkspaceThreadEventPublisher(workspace, access, runtime, tree, 1)) {
      publisher.onNotification(descendant.toString());
      try {
        assertTrue(projecting.await(5, TimeUnit.SECONDS));
        // Even with the database read blocked, submissions return and the queue stays bounded.
        publisher.onNotification(descendant.toString());
        publisher.onNotification(descendant.toString());
      } finally {
        finish.countDown();
      }

      assertEquals(new Threads("2", running), nextEvent());
      assertInstanceOf(Resync.class, nextEvent());
      verifyNoMoreInteractionsAfterSingleProjection();
    }
  }

  @Test
  void skipsTheProjectionForAnUnsubscribedSpace() throws Exception {
    UUID otherRoot = UUID.randomUUID();
    placeThread(otherRoot, otherRoot, UUID.randomUUID());
    placeThread(descendant, root, space);
    WorkspaceThreadDTO idle = row(WorkspaceThreadState.IDLE);
    when(tree.threadSnapshot(space, root)).thenReturn(Optional.of(new ThreadProjection("2", idle)));
    workspace.subscribe(space, events::add);

    try (var publisher = new WorkspaceThreadEventPublisher(workspace, access, runtime, tree, 2)) {
      publisher.onNotification(otherRoot.toString());
      publisher.onNotification(descendant.toString());

      assertEquals(new Threads("2", idle), nextEvent());
      verifyNoMoreInteractionsAfterSingleProjection();
    }
  }

  @Test
  void malformedNotificationRequestsResyncWithoutLookingUpAThread() throws Exception {
    workspace.subscribe(space, events::add);

    try (var publisher = new WorkspaceThreadEventPublisher(workspace, access, runtime, tree, 1)) {
      publisher.onNotification("not-a-thread-id");

      assertInstanceOf(Resync.class, nextEvent());
      verifyNoInteractions(runtime, access, tree);
    }
  }

  private void verifyNoMoreInteractionsAfterSingleProjection() {
    verify(tree).threadSnapshot(space, root);
    verifyNoMoreInteractions(tree);
  }

  private Change nextEvent() throws InterruptedException {
    return events.poll(5, TimeUnit.SECONDS);
  }

  private void placeThread(UUID threadId, UUID rootId, UUID spaceId) {
    UUID session = UUID.randomUUID();
    when(runtime.findRootThreadId(threadId)).thenReturn(Optional.of(rootId));
    when(runtime.findThreadSessionId(rootId)).thenReturn(Optional.of(session));
    when(access.placement(Kind.SESSION, session))
        .thenReturn(Optional.of(new Placement(spaceId, "Workspace", true)));
  }

  private WorkspaceThreadDTO row(WorkspaceThreadState state) {
    return new WorkspaceThreadDTO(root, "Root", state, null, "24", Instant.EPOCH);
  }
}
