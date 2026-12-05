package fun.fengwk.kkstudio.web.events;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.canvas.notification.CanvasVersionEventSource;
import fun.fengwk.kkstudio.canvas.notification.CanvasVersionNotifications;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.HarnessChangeSubscriptions;
import fun.fengwk.kkstudio.harness.codec.RealtimeEventJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.EnvironmentChangeNotifications;
import fun.fengwk.kkstudio.platform.harness.builtin.realtime.HarnessStreamCatchupService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeResponseMapper;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.PublicExecutionTreeQuery;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessChangeNotifications;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessNotificationBinding;
import fun.fengwk.kkstudio.platform.harness.realtime.PostgresqlRealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeBus;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;
import fun.fengwk.kkstudio.platform.pluginhost.credential.PluginCredentialRefreshDispatcher;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeHandler;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeNotifier;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.workspace.WorkspaceNotifications;
import fun.fengwk.kkstudio.workspace.WorkspaceTreeService;

import javax.sql.DataSource;

import java.time.Duration;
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
      DataSource dataSource, ObjectProvider<SystemSettingsSnapshot> settings) {
    // The settings repository publishes through this bus; only the running listener needs the
    // snapshot.
    return new PostgresNotificationBus(
        dataSource,
        () ->
            Duration.ofMillis(
                settings.getObject().get().advanced().postgresqlWorkNotificationPollMillis()),
        () ->
            Duration.ofMillis(
                settings.getObject().get().advanced().postgresqlWorkReconnectBackoffMillis()));
  }

  @Bean
  SmartInitializingSingleton systemSettingsNotificationSubscription(
      NotificationBus bus,
      SystemSettingsChangeHandler handler,
      ObjectProvider<EnvironmentDaemonServer> daemonServerProvider) {
    return () ->
        bus.subscribe(
            SystemSettingsChangeNotifier.TOPIC,
            payload -> {
              handler.onNotification(payload);
              daemonServerProvider.ifAvailable(EnvironmentDaemonServer::resyncSettings);
            },
            () -> {
              handler.onResync();
              daemonServerProvider.ifAvailable(EnvironmentDaemonServer::resyncSettings);
            });
  }

  /** 注册跨节点事件订阅，监听连接由 NotificationBus 的生命周期统一管理。 */
  @Bean
  public SmartInitializingSingleton applicationNotificationSubscriptions(
      NotificationBus bus,
      HarnessChangeNotifications harnessNotifications,
      CanvasVersionNotifications canvasVersionNotifications,
      EnvironmentChangeNotifications environmentChangeNotifications,
      PluginCredentialRefreshDispatcher pluginCredentialRefreshDispatcher,
      WorkspaceNotifications workspace,
      WorkspaceThreadEventPublisher workspaceThreadEvents,
      RealtimeBus realtimeBus,
      HarnessStreamCatchupService streamCatchupService) {
    return () -> {
      HarnessNotificationBinding threadVersions = harnessNotifications.threadVersionsNotification();
      HarnessNotificationBinding threadSnapshots =
          harnessNotifications.threadSnapshotsNotification();
      HarnessNotificationBinding executionTree = harnessNotifications.executionTreeNotification();
      HarnessNotificationBinding interactions = harnessNotifications.interactionsNotification();
      bus.subscribe(
          threadVersions.channel(), threadVersions.onNotification(), threadVersions.onResync());
      bus.subscribe(
          threadSnapshots.channel(),
          payload -> {
            threadSnapshots.onNotification().accept(payload);
            workspaceThreadEvents.onNotification(payload);
          },
          threadSnapshots.onResync());
      bus.subscribe(
          executionTree.channel(), executionTree.onNotification(), executionTree.onResync());
      bus.subscribe(interactions.channel(), interactions.onNotification(), interactions.onResync());
      bus.subscribe(
          WorkspaceNotifications.WORKSPACE_CHANNEL,
          workspace::onNotification,
          workspaceThreadEvents::resync);
      bus.subscribe(
          WorkspaceNotifications.WORKSPACES_CHANNEL,
          workspace::onWorkspacesNotification,
          workspace::resyncWorkspaces);
      bus.subscribe(
          CanvasVersionNotifications.CHANNEL,
          canvasVersionNotifications::onNotification,
          canvasVersionNotifications::broadcastResync);
      // 环境 id 不能定位执行根，所以环境变更需要全量对账待处理交互。
      bus.subscribe(
          EnvironmentChangeNotifications.CHANNEL,
          payload -> {
            environmentChangeNotifications.onNotification(payload);
            interactions.onResync().run();
          },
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
      HarnessChangeSubscriptions harnessChanges,
      RealtimeEventSource realtimeSource,
      RealtimeSubscriptionService realtimeSubscriptions,
      CanvasVersionEventSource canvasVersionSource,
      EnvironmentChangeNotifications environmentChangeNotifications,
      Supplier<ApplicationEventSettings> settingsProvider,
      ThreadTreeSnapshotPublisher threadTreeSnapshotPublisher,
      ThreadSnapshotPublisher threadSnapshotPublisher,
      HarnessThreadService threadService,
      HarnessRuntime runtime,
      WorkspaceNotifications workspace,
      ChatSpaceNotifications chatSpaceNotifications,
      @Qualifier("applicationEventAdmissionExecutor") Executor eventWorker) {
    return new ApplicationEventHub(
        harnessChanges,
        realtimeSource,
        realtimeSubscriptions,
        canvasVersionSource,
        environmentChangeNotifications,
        () -> settingsProvider.get().queueCapacity(),
        threadTreeSnapshotPublisher,
        threadSnapshotPublisher,
        threadService::requireExistingThread,
        threadId -> {
          try {
            PublicExecutionTreeQuery.get(runtime, threadId);
          } catch (DomainException e) {
            if (e.code() != DomainErrorCode.NOT_FOUND) {
              throw e;
            }
            throw new IllegalArgumentException(e.getMessage(), e);
          }
        },
        workspace,
        chatSpaceNotifications,
        threadId -> realtimeSubscriptions.unregister(threadId, eventWorker));
  }

  @Bean(destroyMethod = "close")
  WorkspaceThreadEventPublisher workspaceThreadEventPublisher(
      WorkspaceNotifications workspace,
      ResourceAccess access,
      HarnessRuntime runtime,
      WorkspaceTreeService workspaceTree) {
    return new WorkspaceThreadEventPublisher(workspace, access, runtime, workspaceTree, 128);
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
      HarnessThreadService threadService,
      @Qualifier("applicationEventTreeExecutor") Executor executor,
      @Qualifier("applicationEventHeartbeatScheduler") ScheduledExecutorService scheduler) {
    return new ThreadSnapshotPublisher(executor, threadService::getSnapshots, scheduler);
  }

  @Bean
  public ThreadTreeSnapshotPublisher threadTreeSnapshotPublisher(
      HarnessRuntime runtime, @Qualifier("applicationEventTreeExecutor") Executor executor) {
    return new ThreadTreeSnapshotPublisher(
        executor,
        rootThreadId ->
            HarnessRuntimeResponseMapper.toThreadTreeDtos(
                PublicExecutionTreeQuery.get(runtime, rootThreadId)));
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
