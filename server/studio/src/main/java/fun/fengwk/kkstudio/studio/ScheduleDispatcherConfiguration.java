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
class ScheduleDispatcherConfiguration {
  @Bean(destroyMethod = "shutdown")
  ExecutorService scheduleDrainExecutor() {
    return Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("space-schedule-drain", 0).factory());
  }

  @Bean(destroyMethod = "shutdown")
  ExecutorService scheduleWorkerExecutor() {
    return Executors.newVirtualThreadPerTaskExecutor();
  }

  @Bean(destroyMethod = "shutdown")
  ScheduledExecutorService schedulePollExecutor() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("space-schedule-poll", 0).factory());
  }

  @Bean
  WorkDispatcherLifecycle scheduleLifecycle(
      ScheduleDispatcher schedules,
      ExecutorService scheduleDrainExecutor,
      ExecutorService scheduleWorkerExecutor,
      ScheduledExecutorService schedulePollExecutor,
      NotificationBus notificationBus) {
    var dispatcher =
        new BoundedWorkDispatcher<WorkClaim>(
            "space-schedule",
            2,
            Duration.ofSeconds(1),
            scheduleDrainExecutor,
            scheduleWorkerExecutor,
            schedulePollExecutor,
            () -> schedules.claim().orElse(null),
            schedules::dispatch,
            schedules::release);
    WorkNotifications.subscribe(
        notificationBus, List.of(ScheduleRules.WORK_TYPE), dispatcher::wake);
    return new WorkDispatcherLifecycle(dispatcher, scheduleWorkerExecutor);
  }
}
