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
class SpaceRebuildDispatcherConfiguration {
  @Bean(destroyMethod = "shutdown")
  ExecutorService spaceRebuildDrainExecutor() {
    return Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("space-rebuild-drain", 0).factory());
  }

  @Bean(destroyMethod = "shutdown")
  ExecutorService spaceRebuildWorkerExecutor() {
    return Executors.newVirtualThreadPerTaskExecutor();
  }

  @Bean(destroyMethod = "shutdown")
  ScheduledExecutorService spaceRebuildPollExecutor() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("space-rebuild-poll", 0).factory());
  }

  @Bean
  WorkDispatcherLifecycle spaceRebuildLifecycle(
      SpaceRebuildRecovery rebuilds,
      ExecutorService spaceRebuildDrainExecutor,
      ExecutorService spaceRebuildWorkerExecutor,
      ScheduledExecutorService spaceRebuildPollExecutor,
      NotificationBus notificationBus) {
    var dispatcher =
        new BoundedWorkDispatcher<WorkClaim>(
            "space-rebuild",
            2,
            Duration.ofSeconds(5),
            spaceRebuildDrainExecutor,
            spaceRebuildWorkerExecutor,
            spaceRebuildPollExecutor,
            () -> rebuilds.claim().orElse(null),
            rebuilds::dispatch,
            rebuilds::returnUnstarted);
    WorkNotifications.subscribe(
        notificationBus, List.of(SpaceRebuildRecovery.WORK_TYPE), dispatcher::wake);
    return new WorkDispatcherLifecycle(dispatcher, spaceRebuildWorkerExecutor);
  }
}
