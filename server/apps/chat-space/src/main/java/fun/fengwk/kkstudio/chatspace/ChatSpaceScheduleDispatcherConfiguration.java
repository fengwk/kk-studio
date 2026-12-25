package fun.fengwk.kkstudio.chatspace;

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
class ChatSpaceScheduleDispatcherConfiguration {
  @Bean(destroyMethod = "shutdown")
  ExecutorService chatSpaceScheduleDrainExecutor() {
    return Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("chat-space-schedule-drain", 0).factory());
  }

  @Bean(destroyMethod = "shutdown")
  ExecutorService chatSpaceScheduleWorkerExecutor() {
    return Executors.newVirtualThreadPerTaskExecutor();
  }

  @Bean(destroyMethod = "shutdown")
  ScheduledExecutorService chatSpaceSchedulePollExecutor() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("chat-space-schedule-poll", 0).factory());
  }

  @Bean
  WorkDispatcherLifecycle chatSpaceScheduleLifecycle(
      ChatSpaceScheduleDispatcher schedules,
      ExecutorService chatSpaceScheduleDrainExecutor,
      ExecutorService chatSpaceScheduleWorkerExecutor,
      ScheduledExecutorService chatSpaceSchedulePollExecutor,
      NotificationBus notificationBus) {
    var dispatcher =
        new BoundedWorkDispatcher<WorkClaim>(
            "chat-space-schedule",
            2,
            Duration.ofSeconds(1),
            chatSpaceScheduleDrainExecutor,
            chatSpaceScheduleWorkerExecutor,
            chatSpaceSchedulePollExecutor,
            () -> schedules.claim().orElse(null),
            schedules::dispatch,
            schedules::release);
    WorkNotifications.subscribe(
        notificationBus, List.of(ChatSpaceScheduleRules.WORK_TYPE), dispatcher::wake);
    return new WorkDispatcherLifecycle(dispatcher, chatSpaceScheduleWorkerExecutor);
  }
}
