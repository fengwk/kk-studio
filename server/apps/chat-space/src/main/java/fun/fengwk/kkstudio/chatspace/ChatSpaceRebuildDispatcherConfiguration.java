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
class ChatSpaceRebuildDispatcherConfiguration {
  @Bean(destroyMethod = "shutdown")
  ExecutorService chatSpaceRebuildDrainExecutor() {
    return Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("chat-space-rebuild-drain", 0).factory());
  }

  @Bean(destroyMethod = "shutdown")
  ExecutorService chatSpaceRebuildWorkerExecutor() {
    return Executors.newVirtualThreadPerTaskExecutor();
  }

  @Bean(destroyMethod = "shutdown")
  ScheduledExecutorService chatSpaceRebuildPollExecutor() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("chat-space-rebuild-poll", 0).factory());
  }

  @Bean
  WorkDispatcherLifecycle chatSpaceRebuildLifecycle(
      ChatSpaceRebuildRecovery rebuilds,
      ExecutorService chatSpaceRebuildDrainExecutor,
      ExecutorService chatSpaceRebuildWorkerExecutor,
      ScheduledExecutorService chatSpaceRebuildPollExecutor,
      NotificationBus notificationBus) {
    var dispatcher =
        new BoundedWorkDispatcher<WorkClaim>(
            "chat-space-rebuild",
            2,
            Duration.ofSeconds(5),
            chatSpaceRebuildDrainExecutor,
            chatSpaceRebuildWorkerExecutor,
            chatSpaceRebuildPollExecutor,
            () -> rebuilds.claim().orElse(null),
            rebuilds::dispatch,
            rebuilds::returnUnstarted);
    WorkNotifications.subscribe(
        notificationBus, List.of(ChatSpaceRebuildRecovery.WORK_TYPE), dispatcher::wake);
    return new WorkDispatcherLifecycle(dispatcher, chatSpaceRebuildWorkerExecutor);
  }
}
