package fun.fengwk.kkstudio.web.events;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.canvas.infra.function.ClaimedRun;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionWorkStore;
import fun.fengwk.kkstudio.canvas.notification.CanvasVersionEventSource;
import fun.fengwk.kkstudio.canvas.notification.CanvasVersionNotifications;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.api.HarnessChangeSubscriptions;
import fun.fengwk.kkstudio.harness.codec.RealtimeEventJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.cluster.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.EnvironmentChangeNotifications;
import fun.fengwk.kkstudio.platform.harness.builtin.realtime.HarnessStreamCatchupService;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeResponseMapper;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.PublicExecutionTreeQuery;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessChangeNotifications;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessNotificationBinding;
import fun.fengwk.kkstudio.platform.harness.realtime.PostgresqlRealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeBus;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeEventSource;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRefreshTrigger;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeHandler;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.web.events.postgresql.PostgresqlNotificationHandler;
import fun.fengwk.kkstudio.web.events.postgresql.PostgresqlNotificationLoop;
import fun.fengwk.kkstudio.work.BoundedWorkDispatcher;
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.workspace.WorkspaceNotifications;
import fun.fengwk.kkstudio.workspace.WorkspaceTreeService;

import javax.sql.DataSource;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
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

  /** 全应用共享一个专用 PostgreSQL connection，固定监听全部低延迟通知 channel。 */
  @Bean(destroyMethod = "close")
  public PostgresqlNotificationLoop postgresqlNotificationLoop(
      DataSource dataSource,
      HarnessWorkDispatcher dispatcher,
      @Qualifier("canvasFunctionDispatcher")
          BoundedWorkDispatcher<ClaimedRun> canvasFunctionDispatcher,
      HarnessChangeNotifications harnessNotifications,
      CanvasVersionNotifications canvasVersionNotifications,
      SystemSettingsChangeHandler systemSettingsChangeHandler,
      EnvironmentChangeNotifications environmentChangeNotifications,
      PostgresqlNotificationHandler pluginCatalogNotificationHandler,
      SystemSettingsSnapshot systemSettingsSnapshot,
      ObjectProvider<EnvironmentDaemonServer> daemonServerProvider,
      WorkspaceNotifications workspace,
      ResourceAccess access,
      HarnessRuntime runtime,
      WorkspaceTreeService workspaceTree) {
    HarnessNotificationBinding threadVersions = harnessNotifications.threadVersionsNotification();
    HarnessNotificationBinding threadSnapshots = harnessNotifications.threadSnapshotsNotification();
    HarnessNotificationBinding executionTree = harnessNotifications.executionTreeNotification();
    HarnessNotificationBinding interactions = harnessNotifications.interactionsNotification();
    return new PostgresqlNotificationLoop(
        dataSource,
        List.of(
            // Durable Work 唤醒：payload 是就绪行的 target type，只唤醒负责该类型的调度器；调度器通过 FOR UPDATE SKIP
            // LOCKED
            // 并发抢占。重连后无法得知漏掉了哪些类型，全部唤醒一次。
            new PostgresqlNotificationHandler(
                DurableWorkStore.CHANNEL,
                targetType ->
                    durableWorkDispatcher(targetType, dispatcher, canvasFunctionDispatcher).run(),
                () -> {
                  dispatcher.wake();
                  canvasFunctionDispatcher.wake();
                }),
            // Thread version 仍供平台内部等待者使用；浏览器快照推送订阅 threadSnapshots 通道。
            new PostgresqlNotificationHandler(
                threadVersions.channel(),
                threadVersions.onNotification(),
                threadVersions.onResync()),
            new PostgresqlNotificationHandler(
                threadSnapshots.channel(),
                payload -> {
                  threadSnapshots.onNotification().accept(payload);
                  workspaceThreadChanged(workspace, access, runtime, workspaceTree, payload);
                },
                threadSnapshots.onResync()),
            new PostgresqlNotificationHandler(
                WorkspaceNotifications.CHANNEL, workspace::onNotification, workspace::resync),
            new PostgresqlNotificationHandler(
                WorkspaceNotifications.CHAT_SPACES_CHANNEL,
                workspace::onChatSpacesNotification,
                workspace::resyncChatSpaces),
            // 画布版本失效：Canvas 拥有 canvas_revision 通道、payload 协议与 revision fan-out；Web 只建立 LISTEN
            // 并把信号转发给浏览器事件通道以触发图谱更新
            new PostgresqlNotificationHandler(
                CanvasVersionNotifications.CHANNEL,
                canvasVersionNotifications::onNotification,
                canvasVersionNotifications::broadcastResync),
            // 系统设置同步：集群任一节点修改全局设置提交后，广播通知所有节点原子回读最新快照
            new PostgresqlNotificationHandler(
                SystemSettingsChangeHandler.CHANNEL,
                payload -> {
                  systemSettingsChangeHandler.onNotification(payload);
                  daemonServerProvider.ifAvailable(EnvironmentDaemonServer::resyncSettings);
                },
                () -> {
                  systemSettingsChangeHandler.onResync();
                  daemonServerProvider.ifAvailable(EnvironmentDaemonServer::resyncSettings);
                }),
            // 执行树失效：Thread 写事务内由写入口把 payload 聚合为真实执行根 id，浏览器回读该根的树
            new PostgresqlNotificationHandler(
                executionTree.channel(), executionTree.onNotification(), executionTree.onResync()),
            // 待处理交互失效：ToolInvocation 进出审批/人工输入等待后提交，payload 是真实执行根 id
            new PostgresqlNotificationHandler(
                interactions.channel(), interactions.onNotification(), interactions.onResync()),
            // 环境连接变更：payload 是环境 id，不是执行根；环境精准失效，交互全量对账。
            new PostgresqlNotificationHandler(
                EnvironmentChangeNotifications.CHANNEL,
                payload -> {
                  environmentChangeNotifications.onNotification(payload);
                  interactions.onResync().run();
                },
                () -> {
                  environmentChangeNotifications.broadcastResync();
                  interactions.onResync().run();
                }),
            // Plugin 目录变更：集群任一节点提交配置后广播提示其它节点立即回读权威目录；payload 只作提示、不能作为可信状态，
            // 建连/重连时同样 resync，通知丢失由周期对账追平
            pluginCatalogNotificationHandler),
        () ->
            Duration.ofMillis(
                systemSettingsSnapshot.get().advanced().postgresqlWorkNotificationPollMillis()),
        () ->
            Duration.ofMillis(
                systemSettingsSnapshot.get().advanced().postgresqlWorkReconnectBackoffMillis()));
  }

  /** 流式增量使用独立 LISTEN 连接：realtime 的高频小帧与 durable work / 失效提示互不阻塞，重连也只 resync 实时订阅。 */
  @Bean(destroyMethod = "close")
  public PostgresqlNotificationLoop realtimeNotificationLoop(
      DataSource dataSource,
      RealtimeBus realtimeBus,
      HarnessStreamCatchupService streamCatchupService,
      SystemSettingsSnapshot systemSettingsSnapshot) {
    return createRealtimeNotificationLoop(
        dataSource,
        realtimeBus,
        streamCatchupService,
        () ->
            Duration.ofMillis(
                systemSettingsSnapshot.get().advanced().postgresqlWorkNotificationPollMillis()),
        () ->
            Duration.ofMillis(
                systemSettingsSnapshot.get().advanced().postgresqlWorkReconnectBackoffMillis()));
  }

  static PostgresqlNotificationLoop createRealtimeNotificationLoop(
      DataSource dataSource,
      RealtimeBus realtimeBus,
      HarnessStreamCatchupService streamCatchupService,
      Supplier<Duration> notificationPollIntervalProvider,
      Supplier<Duration> reconnectBackoffProvider) {
    return new PostgresqlNotificationLoop(
        dataSource,
        List.of(
            new PostgresqlNotificationHandler(
                PostgresqlRealtimeEventSource.CHANNEL,
                realtimeBus::onNotification,
                realtimeBus::onResync),
            // 跨节点流式追帧：每条通知只让接收节点对 active owner 做一次 attempt fence。重连不重放历史追帧，
            // 也不回查 head；没有 active owner 时下一次真实请求或 checkpoint 自然收敛。
            new PostgresqlNotificationHandler(
                HarnessStreamCatchupService.CHANNEL,
                streamCatchupService::onNotification,
                () -> {})),
        notificationPollIntervalProvider,
        reconnectBackoffProvider);
  }

  @Bean
  public PostgresqlNotificationHandler pluginCatalogNotificationHandler(
      PluginCatalogRefreshTrigger trigger) {
    return new PostgresqlNotificationHandler(
        PluginConfigurationRepository.CHANNEL,
        ignored -> trigger.requestRefresh(),
        trigger::requestRefresh);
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
      WorkspaceNotifications workspace) {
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
        workspace);
  }

  private static void workspaceThreadChanged(
      WorkspaceNotifications workspace,
      ResourceAccess access,
      HarnessRuntime runtime,
      WorkspaceTreeService workspaceTree,
      String payload) {
    UUID thread;
    try {
      thread = Uuids.parseCanonical(payload, "threadId");
    } catch (IllegalArgumentException ex) {
      workspace.resync();
      return;
    }
    var root = runtime.findRootThreadId(thread);
    if (root.isEmpty()) {
      return;
    }
    var session = access.rootSession(root.get());
    if (session.isEmpty()) {
      return;
    }
    access
        .owner(Kind.SESSION, session.get())
        .ifPresent(
            owner ->
                workspaceTree
                    .threadSnapshot(owner.spaceId(), root.get())
                    .ifPresent(
                        projection ->
                            workspace.threads(
                                owner.spaceId(), projection.treeVersion(), projection.thread())));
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

  /** 全应用事件连接共享一个 heartbeat scheduler；每次 tick 只做异步发送队列入队。 */
  @Bean(name = "applicationEventHeartbeatScheduler", destroyMethod = "shutdown")
  public ScheduledExecutorService applicationEventHeartbeatScheduler() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().name("application-event-heartbeat").daemon(true).factory());
  }

  private static Runnable durableWorkDispatcher(
      String targetType,
      HarnessWorkDispatcher harnessDispatcher,
      BoundedWorkDispatcher<ClaimedRun> canvasFunctionDispatcher) {
    return switch (targetType) {
      case CanvasFunctionWorkStore.TARGET_TYPE -> canvasFunctionDispatcher::wake;
      default -> harnessDispatcher::wake;
    };
  }
}
