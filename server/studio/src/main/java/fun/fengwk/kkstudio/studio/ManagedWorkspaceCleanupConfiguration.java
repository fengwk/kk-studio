package fun.fengwk.kkstudio.studio;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.work.BoundedWorkDispatcher;
import fun.fengwk.kkstudio.work.WorkClaim;
import fun.fengwk.kkstudio.work.WorkDispatcherLifecycle;
import fun.fengwk.kkstudio.work.WorkNotifications;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    prefix = "kk-studio.harness.runtime",
    name = "workers-enabled",
    havingValue = "true")
class ManagedWorkspaceCleanupConfiguration {
  @Bean(destroyMethod = "shutdown")
  ExecutorService workspaceCleanupDrain() {
    return Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("workspace-cleanup-drain", 0).factory());
  }

  @Bean(destroyMethod = "shutdown")
  ExecutorService workspaceCleanupWorkers() {
    return Executors.newVirtualThreadPerTaskExecutor();
  }

  @Bean(destroyMethod = "shutdown")
  ScheduledExecutorService workspaceCleanupPoll() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("workspace-cleanup-poll", 0).factory());
  }

  @Bean
  WorkDispatcherLifecycle workspaceCleanupLifecycle(
      ManagedWorkspaceCleanup cleanup,
      ExecutorService workspaceCleanupDrain,
      ExecutorService workspaceCleanupWorkers,
      ScheduledExecutorService workspaceCleanupPoll,
      NotificationBus notifications) {
    var dispatcher =
        new BoundedWorkDispatcher<WorkClaim>(
            "workspace-cleanup",
            2,
            Duration.ofSeconds(5),
            workspaceCleanupDrain,
            workspaceCleanupWorkers,
            workspaceCleanupPoll,
            () -> cleanup.claim().orElse(null),
            cleanup::dispatch,
            cleanup::returnUnstarted);
    WorkNotifications.subscribe(
        notifications, List.of(ManagedWorkspaceCleanup.WORK_TYPE), dispatcher::wake);
    return new WorkDispatcherLifecycle(dispatcher, workspaceCleanupWorkers);
  }
}
