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
class ChatSpaceMergeDispatcherConfiguration {
  @Bean(destroyMethod = "shutdown")
  ExecutorService chatSpaceMergeDrainExecutor() {
    return Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("chat-space-merge-drain", 0).factory());
  }

  @Bean(destroyMethod = "shutdown")
  ExecutorService chatSpaceMergeWorkerExecutor() {
    return Executors.newVirtualThreadPerTaskExecutor();
  }

  @Bean(destroyMethod = "shutdown")
  ScheduledExecutorService chatSpaceMergePollExecutor() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("chat-space-merge-poll", 0).factory());
  }

  @Bean
  WorkDispatcherLifecycle chatSpaceMergeLifecycle(
      ChatSpaceMerges merges,
      ExecutorService chatSpaceMergeDrainExecutor,
      ExecutorService chatSpaceMergeWorkerExecutor,
      ScheduledExecutorService chatSpaceMergePollExecutor,
      NotificationBus notificationBus) {
    var dispatcher =
        new BoundedWorkDispatcher<WorkClaim>(
            "chat-space-merge",
            2,
            Duration.ofSeconds(1),
            chatSpaceMergeDrainExecutor,
            chatSpaceMergeWorkerExecutor,
            chatSpaceMergePollExecutor,
            () -> merges.claim().orElse(null),
            merges::dispatch,
            merges::release);
    WorkNotifications.subscribe(
        notificationBus, List.of(ChatSpaceMerges.WORK_TYPE), dispatcher::wake);
    return new WorkDispatcherLifecycle(dispatcher, chatSpaceMergeWorkerExecutor);
  }
}
