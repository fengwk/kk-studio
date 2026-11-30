package fun.fengwk.kkstudio.web.events;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.workspace.WorkspaceNotifications;
import fun.fengwk.kkstudio.workspace.WorkspaceTreeService;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * LISTEN only submits work; one worker orders same-root reads and delivery, even at equal versions.
 */
@Slf4j
final class WorkspaceThreadEventPublisher implements AutoCloseable {
  private final WorkspaceNotifications workspace;
  private final ResourceAccess access;
  private final HarnessRuntime runtime;
  private final WorkspaceTreeService tree;
  private final ThreadPoolExecutor worker;

  WorkspaceThreadEventPublisher(
      WorkspaceNotifications workspace,
      ResourceAccess access,
      HarnessRuntime runtime,
      WorkspaceTreeService tree,
      int queueCapacity) {
    this.workspace = workspace;
    this.access = access;
    this.runtime = runtime;
    this.tree = tree;
    this.worker =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(queueCapacity),
            Thread.ofPlatform().name("workspace-thread-events").daemon(true).factory());
  }

  synchronized void onNotification(String payload) {
    if (worker.isShutdown() || !workspace.hasSpaceListeners()) {
      return;
    }
    UUID thread;
    try {
      thread = Uuids.parseCanonical(payload, "threadId");
    } catch (IllegalArgumentException ex) {
      resync();
      return;
    }
    try {
      worker.execute(() -> project(thread));
    } catch (RejectedExecutionException ex) {
      resync();
    }
  }

  synchronized void resync() {
    if (!worker.isShutdown()) {
      // A full read replaces pending projections. Send recovery after any read already in flight
      // so an older same-version row cannot be delivered behind the recovery signal.
      worker.getQueue().clear();
      worker.execute(workspace::resync);
    }
  }

  private void project(UUID thread) {
    try {
      if (!workspace.hasSpaceListeners()) {
        return;
      }
      var root = runtime.findRootThreadId(thread).orElse(null);
      if (root == null) {
        return;
      }
      var space =
          runtime
              .findThreadSessionId(root)
              .flatMap(session -> access.placement(Kind.SESSION, session))
              .orElse(null);
      if (space != null && workspace.hasSpaceListeners(space.workspaceId())) {
        tree.threadSnapshot(space.workspaceId(), root)
            .ifPresent(
                row -> workspace.threads(space.workspaceId(), row.treeVersion(), row.thread()));
      }
    } catch (RuntimeException ex) {
      log.warn("workspace thread projection failed; errorType={}", ex.getClass().getName());
      workspace.resync();
    }
  }

  @Override
  public synchronized void close() {
    worker.shutdownNow();
  }
}
