package fun.fengwk.kkstudio.web.events;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.codec.RealtimeEventJsonCodec;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifications;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.builtin.realtime.HarnessStreamCatchupService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessChangeNotifications;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessNotificationBinding;
import fun.fengwk.kkstudio.platform.harness.realtime.PostgresqlRealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeBus;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.platform.pluginhost.credential.PluginCredentialRefreshDispatcher;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeHandler;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeNotifier;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import javax.sql.DataSource;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 事件通道组合：严格帧 codec 与传输无关的 {@link ApplicationEventHub}。 */
@Configuration(proxyBeanMethods = false)
public class ApplicationEventConfiguration {

  @Bean
  public EventFrameCodec eventFrameCodec(JsonMapper webMapper) {
    return new EventFrameCodec(new RealtimeEventJsonCodec(), webMapper);
  }

  /** 浏览器事件通道设置在每次使用时从共享 {@link SystemSettingsSnapshot} 读取；每条新 WebSocket 连接将其当前配置冻结为连接级快照。 */
  @Bean
  public Supplier<ApplicationEventSettings> applicationEventSettingsProvider(
      SystemSettingsSnapshot systemSettingsSnapshot) {
    return () -> {
      SystemSettings.Advanced advanced = systemSettingsSnapshot.get().advanced();
      return new ApplicationEventSettings(
          advanced.applicationEventQueueCapacity(),
          advanced.applicationEventMaxBytes(),
          advanced.applicationEventSendTimeoutMillis(),
          advanced.applicationEventHeartbeatIntervalMillis());
    };
  }

  @Bean(destroyMethod = "close")
  public PostgresNotificationBus notificationBus(
      DataSource dataSource,
      ObjectProvider<SystemSettingsSnapshot> settings,
      ObjectProvider<SystemSettingsChangeHandler> settingsChanges) {
    // The settings repository publishes through this bus; resolve settings beans only on the
    // listener.
    return new PostgresNotificationBus(
        dataSource,
        Set.of(PostgresqlRealtimeEventSource.CHANNEL, HarnessStreamCatchupService.CHANNEL),
        () ->
            Duration.ofMillis(
                settings.getObject().get().advanced().postgresqlWorkNotificationPollMillis()),
        () ->
            Duration.ofMillis(
                settings.getObject().get().advanced().postgresqlWorkReconnectBackoffMillis()),
        Duration.ofMinutes(1),
        () -> settingsChanges.getObject().checkVersion());
  }

  @Bean
  SmartInitializingSingleton systemSettingsNotificationSubscription(
      NotificationBus bus, SystemSettingsChangeHandler handler) {
    return () ->
        bus.subscribe(
            SystemSettingsChangeNotifier.TOPIC, handler::onNotification, handler::onResync);
  }

  /** 注册跨节点事件订阅，监听连接由 NotificationBus 的生命周期统一管理。 */
  @Bean
  public SmartInitializingSingleton applicationNotificationSubscriptions(
      NotificationBus bus,
      HarnessChangeNotifications harnessNotifications,
      EnvironmentChangeNotifications environmentChangeNotifications,
      PluginCredentialRefreshDispatcher pluginCredentialRefreshDispatcher,
      RealtimeBus realtimeBus,
      HarnessStreamCatchupService streamCatchupService) {
    return () -> {
      HarnessNotificationBinding threadSnapshots =
          harnessNotifications.threadSnapshotsNotification();
      HarnessNotificationBinding executionTree = harnessNotifications.executionTreeNotification();
      HarnessNotificationBinding interactions = harnessNotifications.interactionsNotification();
      bus.subscribe(
          threadSnapshots.channel(), threadSnapshots.onNotification(), threadSnapshots.onResync());
      bus.subscribe(
          executionTree.channel(), executionTree.onNotification(), executionTree.onResync());
      bus.subscribe(interactions.channel(), interactions.onNotification(), interactions.onResync());
      bus.subscribe(
          EnvironmentChangeNotifications.CHANNEL,
          environmentChangeNotifications::onNotification,
          environmentChangeNotifications::broadcastResync);
      bus.subscribe(
          PluginConfigurationService.CHANGED_TOPIC,
          ignored -> pluginCredentialRefreshDispatcher.wake(),
          pluginCredentialRefreshDispatcher::wake);
      subscribeRealtime(bus, realtimeBus, streamCatchupService);
    };
  }

  static void subscribeRealtime(
      NotificationBus bus,
      RealtimeBus realtimeBus,
      HarnessStreamCatchupService streamCatchupService) {
    bus.subscribe(
        PostgresqlRealtimeEventSource.CHANNEL, realtimeBus::onNotification, realtimeBus::onResync);
    // 追帧请求只唤醒当前 active owner；重连不重放历史请求。
    bus.subscribe(
        HarnessStreamCatchupService.CHANNEL, streamCatchupService::onNotification, () -> {});
  }

  @Bean(destroyMethod = "close")
  public ApplicationEventHub applicationEventHub(
      HarnessChangeNotifications harnessChanges,
      RealtimeEventSource realtimeSource,
      RealtimeSubscriptionService realtimeSubscriptions,
      EnvironmentChangeNotifications environmentChangeNotifications,
      HarnessPlacementQuery placements,
      Supplier<ApplicationEventSettings> settingsProvider,
      ThreadSnapshotPublisher threadSnapshotPublisher,
      HarnessThreadService threadService,
      ChatSpaceNotifications chatSpaceNotifications,
      @Qualifier("applicationEventAdmissionExecutor") Executor eventWorker) {
    return new ApplicationEventHub(
        harnessChanges,
        realtimeSource,
        realtimeSubscriptions,
        environmentChangeNotifications,
        new EnvironmentInteractionResolver(eventWorker, placements::interactionRootsForEnvironment),
        () -> settingsProvider.get().queueCapacity(),
        threadSnapshotPublisher,
        threadService::requireExistingThread,
        chatSpaceNotifications,
        threadId -> realtimeSubscriptions.unregister(threadId, eventWorker));
  }

  @Bean(name = "applicationEventTreeExecutor", destroyMethod = "shutdownNow")
  public ThreadPoolExecutor applicationEventTreeExecutor() {
    return new ThreadPoolExecutor(
        2,
        2,
        0,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(128),
        Thread.ofPlatform().name("application-event-tree-", 0).daemon(true).factory(),
        new ThreadPoolExecutor.AbortPolicy());
  }

  @Bean
  public ThreadSnapshotPublisher threadSnapshotPublisher(
      EnvironmentChangeNotifications notifications,
      SpaceRelations spaces,
      HarnessThreadTreeActorQuery actors,
      HarnessThreadService threadService,
      @Qualifier("applicationEventTreeExecutor") Executor executor,
      @Qualifier("applicationEventHeartbeatScheduler") ScheduledExecutorService scheduler) {
    var index =
        new ThreadEnvironmentIndex(
            notifications,
            (threadId, snapshot) -> {
              var ids = new HashSet<>(actors.placementEnvironments(threadId));
              spaces
                  .placement(
                      DecimalLongs.parsePositive(snapshot.getThread().getSessionId(), "sessionId"))
                  .ifPresent(binding -> ids.add(binding.environmentId()));
              return ids;
            });
    return new ThreadSnapshotPublisher(index, executor, threadService::getSnapshots, scheduler);
  }

  /** 节点共享的出站查权与租约清理资源，不把 JDBC 转移到传输、保活或 LISTEN 线程。 */
  @Bean(name = "applicationEventAdmissionExecutor", destroyMethod = "shutdown")
  public Executor applicationEventAdmissionExecutor() {
    return new ThreadPoolExecutor(
        4,
        4,
        0,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(128),
        Thread.ofPlatform().name("application-event-admission-", 0).daemon(true).factory(),
        new ThreadPoolExecutor.AbortPolicy());
  }

  /** 全应用事件连接共享的保活和发送超时调度器。 */
  @Bean(name = "applicationEventHeartbeatScheduler", destroyMethod = "shutdown")
  public ScheduledExecutorService applicationEventHeartbeatScheduler() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().name("application-event-heartbeat").daemon(true).factory());
  }
}
