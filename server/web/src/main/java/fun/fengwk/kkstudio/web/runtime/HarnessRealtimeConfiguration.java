package fun.fengwk.kkstudio.web.runtime;

import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextSnapshotFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.builtin.port.ModelCheckpointRequester;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodePresence;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.builtin.realtime.HarnessStreamCatchupNotificationCodec;
import fun.fengwk.kkstudio.platform.harness.builtin.realtime.HarnessStreamCatchupService;
import fun.fengwk.kkstudio.platform.harness.realtime.ClusterRealtimePayloadClient;
import fun.fengwk.kkstudio.platform.harness.realtime.PostgresqlRealtimeEventSink;
import fun.fengwk.kkstudio.platform.harness.realtime.PostgresqlRealtimeEventSource;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeBus;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeNotificationCodec;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimePayloadBuffer;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Realtime 组合：通知 codec、超限 payload 缓冲、本地优先总线，以及流式追帧 codec 与应用服务。
 *
 * <p>总线同时作为 Runtime 的 sink 与浏览器订阅的 source；REFERENCE 回拉在总线自有的虚拟线程上执行，随总线关闭。追帧服务不创建任何 durable 写入。
 */
@Configuration(proxyBeanMethods = false)
public class HarnessRealtimeConfiguration {

  private static final int REFERENCE_RESOLVER_CONCURRENCY = 32;
  private static final int REFERENCE_RESOLVER_QUEUE_CAPACITY = 1024;

  @Bean
  public RealtimeNotificationCodec realtimeNotificationCodec() {
    return new RealtimeNotificationCodec();
  }

  /** Oversize realtime payload 的 owner 短期内存；sink 写入、内部 controller 按 payloadId 读取，bus close 时释放。 */
  @Bean(destroyMethod = "close")
  public RealtimePayloadBuffer realtimePayloadBuffer() {
    return new RealtimePayloadBuffer();
  }

  /** 本地优先总线同时作为 Runtime 的 sink 与浏览器订阅的 source；REFERENCE 回拉在总线自有的虚拟线程上执行，随总线关闭。 */
  @Bean(destroyMethod = "close")
  public RealtimeBus realtimeBus(
      NotificationBus notificationBus,
      RealtimeNotificationCodec notificationCodec,
      @Qualifier("nodeInstanceId") UUID nodeInstanceId,
      RealtimeSubscriptionService realtimeSubscriptions,
      NodeRpc rpc,
      RealtimePayloadBuffer realtimePayloadBuffer,
      ContextSnapshotFactory contextSnapshotFactory) {
    ClusterRealtimePayloadClient payloadClient = new ClusterRealtimePayloadClient(rpc);
    return new RealtimeBus(
        nodeInstanceId,
        notificationCodec,
        new PostgresqlRealtimeEventSource(),
        new PostgresqlRealtimeEventSink(
            notificationBus, notificationCodec, nodeInstanceId, realtimePayloadBuffer),
        realtimeSubscriptions::hasRemoteSubscription,
        payloadClient::fetch,
        realtimePayloadBuffer,
        newReferenceResolver(contextSnapshotFactory));
  }

  static ExecutorService newReferenceResolver(ContextSnapshotFactory contextSnapshotFactory) {
    return ContextExecutorService.wrap(
        new ThreadPoolExecutor(
            REFERENCE_RESOLVER_CONCURRENCY,
            REFERENCE_RESOLVER_CONCURRENCY,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(REFERENCE_RESOLVER_QUEUE_CAPACITY),
            Thread.ofVirtual().factory(),
            new ThreadPoolExecutor.AbortPolicy()),
        contextSnapshotFactory);
  }

  /** 流式追帧通知的严格 envelope codec；仅供 realtime 专用 LISTEN 连接与跨节点发布使用。 */
  @Bean
  public HarnessStreamCatchupNotificationCodec harnessStreamCatchupNotificationCodec() {
    return new HarnessStreamCatchupNotificationCodec();
  }

  /**
   * 流式追帧应用服务：本地 active owner 优先，只有存在其它活跃节点时才向专用 channel 发布一次提示。
   *
   * <p>本服务不创建任何 durable 写入；checkpoint 仍由 Builtin 的 active execution 在提交后发布既有 {@code
   * MODEL_CHECKPOINT}。
   */
  @Bean
  public HarnessStreamCatchupService harnessStreamCatchupService(
      HarnessRuntime runtime,
      ModelCheckpointRequester checkpointRequester,
      ClusterNodePresence clusterNodePresence,
      NotificationBus notificationBus,
      @Qualifier("nodeInstanceId") UUID nodeInstanceId,
      HarnessStreamCatchupNotificationCodec notificationCodec,
      HarnessVisibility visibility,
      PlatformTransactionManager transactionManager) {
    TransactionTemplate admissionTransactions = new TransactionTemplate(transactionManager);
    admissionTransactions.setName("harness-stream-catchup-admission");
    admissionTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    return new HarnessStreamCatchupService(
        runtime,
        checkpointRequester,
        clusterNodePresence,
        notificationBus,
        nodeInstanceId,
        notificationCodec,
        visibility,
        admissionTransactions);
  }
}
