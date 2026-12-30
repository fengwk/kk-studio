package fun.fengwk.kkstudio.web.events;

import lombok.extern.slf4j.Slf4j;
import org.eclipse.jetty.websocket.api.StatusCode;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry.Registration;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.ClientFrame;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.FileGrantFrame;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.IdeUseFrame;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.P2pOffer;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.RefreshFrame;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.SubscriptionFrame;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * 一条浏览器 events 流的连接生命周期：帧分发、心跳、周期认证与撤权触发、关闭与 IDE 使用证明释放。
 *
 * <p>{@code closed} 与出站关停由 {@code closeLock} 保护，订阅与推送状态由共用的 {@link ClientEventSubscriptions}
 * 持有；定时心跳与撤权复查只在连接工作线程上推进。
 */
@Slf4j
final class ClientEventConnection {

  private static final long AUTHENTICATION_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(59);

  /** 本连接在 IDE 使用登记表中的身份：连接身份与登记代际。 */
  record BrowserRegistration(ConnectionIdentity identity, long generation) {}

  /** 登录账号绑定：账号服务、登录令牌、所属用户与登录失效时的撤销回调。 */
  record AccountBinding(
      StudioAccountService accounts,
      String token,
      Long userId,
      Consumer<ClientEventConnection> loginRequired) {}

  /** 两棵树的事件投影发布器与执行器。 */
  record TreeProjection(
      ChatSpaceTreeEventPublisher chatSpaceTreePublisher,
      ThreadTreeEventPublisher threadTreePublisher,
      Executor executor) {}

  private final EventFrameCodec codec;
  private final IdeBrowserUseRegistry browserUseRegistry;
  private final ConnectionIdentity identity;
  private final long generation;
  private final long heartbeatIntervalMillis;
  private final EventStreamSender sender;
  private final String token;
  private final Long userId;
  private final StudioAccountService accounts;
  private final Consumer<ClientEventConnection> loginRequired;
  private final AtomicLong accessRevision;
  final AtomicBoolean tickRunning = new AtomicBoolean();
  final AtomicBoolean accessReviewRunning = new AtomicBoolean();
  private long lastPeriodicAuthenticationCheckNanos;
  private final ReentrantLock closeLock = new ReentrantLock();
  private final List<Runnable> pendingActions = new ArrayList<>();
  private final ClientEventSubscriptions subscriptions;
  private long lastHeartbeatNanos;
  private volatile boolean closed;

  ClientEventConnection(
      ApplicationEventHub hub,
      EventFrameCodec codec,
      IdeBrowserUseRegistry browserUseRegistry,
      BrowserRegistration registration,
      long heartbeatIntervalMillis,
      EventStreamSender sender,
      AccountBinding account,
      SpaceAccess chatSpaces,
      HarnessVisibility harnessVisibility,
      TreeProjection treeProjection,
      AtomicLong accessRevision,
      long nowNanos) {
    this.codec = codec;
    this.browserUseRegistry = browserUseRegistry;
    this.identity = registration.identity();
    this.generation = registration.generation();
    this.heartbeatIntervalMillis = heartbeatIntervalMillis;
    this.sender = sender;
    this.token = account.token();
    this.userId = account.userId();
    this.accounts = account.accounts();
    this.loginRequired = account.loginRequired();
    this.accessRevision = accessRevision;
    this.lastPeriodicAuthenticationCheckNanos = nowNanos;
    this.subscriptions =
        new ClientEventSubscriptions(
            hub,
            codec,
            sender,
            userId,
            accessRevision,
            chatSpaces,
            harnessVisibility,
            treeProjection,
            this);
    this.lastHeartbeatNanos = nowNanos;
  }

  void lockClose() {
    closeLock.lock();
  }

  /** 调用方持有 closeLock；动作在最外层 {@link #unlockClose()} 释放该锁之后执行。 */
  void runAfterUnlock(Runnable action) {
    pendingActions.add(action);
  }

  /** 释放 closeLock；最外层释放后逐个执行排队动作，全部执行后抛出首个异常并附带其余异常。 */
  void unlockClose() {
    List<Runnable> actions = List.of();
    if (closeLock.getHoldCount() == 1 && !pendingActions.isEmpty()) {
      actions = List.copyOf(pendingActions);
      pendingActions.clear();
    }
    closeLock.unlock();
    Throwable fatal = null;
    for (Runnable action : actions) {
      try {
        action.run();
      } catch (RuntimeException | Error error) {
        if (fatal == null) {
          fatal = error;
        } else {
          fatal.addSuppressed(error);
        }
      }
    }
    if (fatal instanceof RuntimeException runtime) {
      throw runtime;
    }
    if (fatal instanceof Error error) {
      throw error;
    }
  }

  void start() {
    lockClose();
    try {
      if (closed) {
        return;
      }
      enqueueControl(
          codec.connected(
              identity.eventNodeId(), identity.connectionId(), heartbeatIntervalMillis));
    } finally {
      unlockClose();
    }
  }

  boolean isClosed() {
    return closed;
  }

  UUID connectionId() {
    return identity.connectionId();
  }

  void handle(
      String payload, Consumer<FileGrantFrame> fileGrantIssuer, Consumer<P2pOffer> p2pOffer) {
    if (closed) {
      return;
    }
    ClientFrame frame;
    try {
      frame = codec.decode(payload);
    } catch (RuntimeException error) {
      fail(
          EventFrameCodec.INVALID_FRAME,
          "invalid frame: " + error.getMessage(),
          StatusCode.PROTOCOL);
      return;
    }
    switch (frame) {
      case SubscriptionFrame subscription -> {
        ResourceKey resource = bindResource(subscription.resource());
        if (subscription.type() == EventFrameCodec.SubscriptionType.SUBSCRIBE) {
          subscriptions.subscribe(
              resource,
              subscription.afterEntryId(),
              subscription.subscriptionId(),
              subscription.afterTreeCursor());
        } else {
          subscriptions.unsubscribe(resource);
        }
      }
      case RefreshFrame refresh -> subscriptions.refresh(bindResource(refresh.resource()));
      case IdeUseFrame ideUse -> acceptIdeUse(ideUse.use());
      case FileGrantFrame request -> fileGrantIssuer.accept(request);
      case P2pOffer offer -> p2pOffer.accept(offer);
    }
  }

  private ResourceKey bindResource(ResourceKey resource) {
    if (resource.kind() == ResourceKind.WORKBENCH_TABS) {
      return new ResourceKey(ResourceKind.WORKBENCH_TABS, userId);
    }
    if (resource.kind() == ResourceKind.CHAT_SPACES) {
      return new ResourceKey(ResourceKind.CHAT_SPACES, userId);
    }
    return resource;
  }

  /** 登录复核后，在同一 closeLock 内完成 ide-use 裁决与 ack。 */
  private void acceptIdeUse(IdeBrowserUse usage) {
    if (closed || recheckAuthentication() == null) {
      return;
    }
    lockClose();
    try {
      if (closed) {
        return;
      }
      Registration registration = browserUseRegistry.accept(identity, generation, usage);
      switch (registration.acceptance()) {
        case ACCEPTED, UNCHANGED -> {
          enqueueControl(codec.ideUseAccepted(usage.revision(), registration.intents()));
        }
        case BROWSER_SESSION_MISMATCH -> rejectIdeUse(
            "browserSessionId is fixed for this connection");
        case REVISION_CONFLICT -> rejectIdeUse(
            "ide-use revision must increase and keep identical content for the same revision");
        case DISCONNECTED -> {
          // closeLock 已与关闭互斥；这里只在登记已释放时安全忽略。
        }
      }
    } finally {
      unlockClose();
    }
  }

  private void rejectIdeUse(String message) {
    enqueueControl(codec.error(EventFrameCodec.IDE_USE_REJECTED, message));
  }

  void heartbeat(long nowNanos) {
    lockClose();
    try {
      if (closed
          || nowNanos - lastHeartbeatNanos
              < TimeUnit.MILLISECONDS.toNanos(heartbeatIntervalMillis)) {
        return;
      }
      lastHeartbeatNanos = nowNanos;
      enqueueHeartbeat();
    } finally {
      unlockClose();
    }
  }

  private void enqueueHeartbeat() {
    enqueueControl(codec.heartbeat());
  }

  private void enqueueControl(String frame) {
    switch (sender.enqueue(frame)) {
      case ACCEPTED, CLOSED -> {}
      case BACKPRESSURE, TOO_LARGE -> failBackpressure();
    }
  }

  void authenticationTick(long nowNanos) {
    // Explicit actions and notification reviews do not postpone the fallback.
    if (!closed
        && nowNanos - lastPeriodicAuthenticationCheckNanos >= AUTHENTICATION_INTERVAL_NANOS) {
      lastPeriodicAuthenticationCheckNanos = nowNanos;
      subscriptions.reviewSubscriptions();
    }
  }

  void reviewAccessChanges() {
    long reviewed;
    do {
      try {
        do {
          reviewed = accessRevision.get();
          subscriptions.reviewSubscriptions();
        } while (!closed && accessRevision.get() != reviewed);
      } finally {
        accessReviewRunning.set(false);
      }
      // Catch a notice received between the last revision check and releasing the worker slot.
    } while (!closed
        && accessRevision.get() != reviewed
        && accessReviewRunning.compareAndSet(false, true));
  }

  void authorizationFailed(RuntimeException error) {
    log.warn(
        "closing event channel connection {} after authorization failure",
        identity.connectionId(),
        error);
    fail(EventFrameCodec.SEND_FAILED, "Authorization check failed", StatusCode.SERVER_ERROR);
  }

  StudioPrincipal recheckAuthentication() {
    final StudioPrincipal current;
    try {
      current = ClientWebSocketHandler.authenticate(accounts, token, userId);
    } catch (RuntimeException error) {
      log.warn(
          "closing event channel connection {} after authentication recheck failure",
          identity.connectionId(),
          error);
      fail(EventFrameCodec.SEND_FAILED, "Authentication check failed", StatusCode.SERVER_ERROR);
      return null;
    }
    if (current == null) {
      loginRequired.accept(this);
    }
    return current;
  }

  void failBackpressure() {
    fail(EventFrameCodec.BACKPRESSURE, "event queue is full", StatusCode.TRY_AGAIN_LATER);
  }

  /** 立即撤销订阅与使用证明；发送器以末尾 error + FIN 或背压 RST 结束事件流。 */
  void fail(String code, String message, int closeCode) {
    try {
      sender.fail(codec.error(code, message), closeCode, code);
    } finally {
      close();
    }
  }

  void close() {
    lockClose();
    try {
      if (closed) {
        return;
      }
      closed = true;
      // 已失败的发送链保留待投递的 error 帧；正常断线只释放排队帧。
      sender.discard();
      subscriptions.detachAll();
      List<EnvironmentId> endedEnvironments = browserUseRegistry.unregister(identity, generation);
      runAfterUnlock(() -> browserUseRegistry.publishConnectionEnded(identity, endedEnvironments));
    } finally {
      unlockClose();
    }
  }

  /** Release an ended stream even if its reader or writer is waiting on other work. */
  void disconnect() {
    try {
      close();
    } finally {
      // A terminal application error, if queued, is written before FIN by the sender.
      sender.finish();
    }
  }

  /** 应用 shutdown：停止该流的事件投递，再由宿主关闭承载。 */
  void shutdown() {
    fail(EventFrameCodec.SEND_FAILED, "event channel is shutting down", StatusCode.SERVICE_RESTART);
  }
}
