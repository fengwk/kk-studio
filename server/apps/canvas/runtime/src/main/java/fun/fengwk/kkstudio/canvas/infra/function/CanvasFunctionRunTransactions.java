package fun.fengwk.kkstudio.canvas.infra.function;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.canvas.CanvasDocument;
import fun.fengwk.kkstudio.canvas.CanvasFunctionResourcePin;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.CanvasResource;
import fun.fengwk.kkstudio.canvas.NodeRecord;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionBinding;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenOutput;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenReference;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonObject;
import fun.fengwk.kkstudio.canvas.infra.platform.PlatformCanvasFunctionBlobAccess;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasResourceLifecycle;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionResourcePinRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasResourceRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.account.StudioUserLock.Availability;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.harness.prompt.PluginPromptTaskService;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Canvas Function 状态机的短事务边界。
 *
 * <p>外部计算不持有数据库事务。本类负责启动、提交意图、提交确认、检查点、人工核查解除、取消与终态收敛，并在同一事务内维护 Run、资源 pin 与画布版本；针对同一画布的写入按
 * document、node、run 的固定顺序加锁。
 *
 * <p>Worker 写回必须同时匹配 {@code requestId} 与 {@code leaseToken}；租约失效后不能再更新状态。启动时冻结输入资源并写入 INPUT pin；输出
 * Resource 行与 OUTPUT pin 由宿主物化事务同事务写入。成功时预分配的目标资源接管节点所有权；失败或确定取消时释放本次 Run 的 pin 并丢弃未挂接输出。
 * 外部提交结果不明时收敛为 UNKNOWN，保留 pin 与冻结计划，只能由人工核查后继续查询原任务或确认失败/取消。
 *
 * <p>锁序、行构造与状态写入下沉到 {@link CanvasFunctionRunPersistence}，启动时的冻结计划下沉到 {@link
 * CanvasFunctionRunPlan}，输出槽位校验与 核查文本规则分别由 {@link CanvasFunctionRunOutputs} 与 {@link
 * CanvasFunctionRunTexts} 承担；本类保留全部事务入口。
 */
@Component
public class CanvasFunctionRunTransactions {

  private static final String ACTOR_REVOKED =
      "Function Run actor no longer has access to this Canvas";

  /** 目录版本围栏失败的唯一消息：客户端应刷新目录，而不是重试或退回当前同名定义。 */
  private static final String CATALOG_CHANGED_MESSAGE =
      "Canvas Function catalog changed; refresh the directory before starting this function";

  private final PostgresqlCanvasStore canvasStore;
  private final PostgresqlCanvasFunctionRunRepository runRepository;
  private final PostgresqlCanvasFunctionResourcePinRepository refRepository;
  private final PostgresqlCanvasResourceRepository resourceRepository;
  private final PluginCanvasFunctionCatalogSource catalogSource;
  private final CanvasFunctionArgsCodec argsCodec;
  private final CanvasResourceLifecycle resourceLifecycle;
  private final CanvasFunctionRunPersistence persistence;
  private final CanvasFunctionRunPlan plan;
  private final CanvasFunctionRunOutputs outputs;
  private final CanvasFunctionRunStateCodec stateCodec;
  private final Clock clock;
  private final SpaceAccess chatSpaceAccess;
  private final StudioUserLock users;
  private final ObjectProvider<PluginPromptTasks> promptTasks;

  public CanvasFunctionRunTransactions(
      PostgresqlCanvasStore canvasStore,
      PostgresqlCanvasResourceRepository resourceRepository,
      PostgresqlCanvasFunctionRunRepository runRepository,
      PostgresqlCanvasFunctionResourcePinRepository refRepository,
      PluginCanvasFunctionCatalogSource catalogSource,
      CanvasFunctionArgsCodec argsCodec,
      CanvasFunctionRunStateCodec stateCodec,
      CanvasResourceLifecycle resourceLifecycle,
      PlatformCanvasFunctionBlobAccess blobAccess,
      Clock clock,
      SpaceAccess chatSpaceAccess,
      StudioUserLock users,
      ObjectProvider<PluginPromptTasks> promptTasks) {
    this.canvasStore = Objects.requireNonNull(canvasStore, "canvasStore");
    this.runRepository = Objects.requireNonNull(runRepository, "runRepository");
    this.refRepository = Objects.requireNonNull(refRepository, "refRepository");
    this.resourceRepository = Objects.requireNonNull(resourceRepository, "resourceRepository");
    this.catalogSource = Objects.requireNonNull(catalogSource, "catalogSource");
    this.argsCodec = Objects.requireNonNull(argsCodec, "argsCodec");
    this.resourceLifecycle = Objects.requireNonNull(resourceLifecycle, "resourceLifecycle");
    this.stateCodec = Objects.requireNonNull(stateCodec, "stateCodec");
    this.chatSpaceAccess = Objects.requireNonNull(chatSpaceAccess, "chatSpaceAccess");
    this.users = Objects.requireNonNull(users, "users");
    this.promptTasks = Objects.requireNonNull(promptTasks, "promptTasks");
    // 毫秒精度是 Run 时间的既有契约（列类型 timestamptz(3)）：同一事务内多次 clock.instant() 必须可比，
    // 且本类与持久化协作者必须共用同一个已截断时钟，否则 terminal/checkpoint 会把纳秒写进库。
    this.clock = Clock.tick(Objects.requireNonNull(clock, "clock"), Duration.ofMillis(1));
    this.persistence =
        new CanvasFunctionRunPersistence(canvasStore, runRepository, stateCodec, this.clock);
    this.plan = new CanvasFunctionRunPlan(canvasStore, resourceRepository, blobAccess);
    this.outputs = new CanvasFunctionRunOutputs(resourceRepository, blobAccess);
  }

  /**
   * 启动新的 FunctionRun；精确 {@code requestId} 重放无需目录租用，经行锁确认后返回已接受的运行。
   *
   * <p>非重放请求在获取行锁前取得目录租用，用于冻结完整函数定义并校验客户端 {@code expectedVersion} 的定义 fingerprint（函数已移除同样是版本冲突），
   * 然后才冻结输入清单、创建输入 pin 并构造 {@code PENDING} 提交事实，同时将画布版本推进一次。未安装的插件函数无法解析，因此保持节点内容只读且不会产生新的队列事实。
   *
   * <p>目录租用一直持有到真实事务的 {@code afterCompletion}（提交与回滚都释放），而不是在方法返回前关闭：外部提交前的 preflight 与
   * 冻结计划必须始终锚定同一目录实例。
   */
  @Transactional
  public CanvasFunctionStartResult start(
      UUID canvasId,
      UUID nodeId,
      String requestId,
      CanvasFunctionVersion expectedVersion,
      StudioPrincipal principal) {
    Objects.requireNonNull(canvasId, "canvasId");
    Objects.requireNonNull(nodeId, "nodeId");
    Objects.requireNonNull(expectedVersion, "expectedVersion");
    UUID validatedRequestId = CanvasFunctionRequestIds.validate(requestId);
    UUID actorUserId = Objects.requireNonNull(principal.userId(), "actorUserId");
    CanvasFunctionRun observed = runRepository.findByNodeId(nodeId).orElse(null);
    PluginCanvasFunctionCatalogSource.Lease lease = null;
    if (observed == null || !observed.requestId().equals(validatedRequestId)) {
      lease = catalogSource.acquire(actorUserId);
      registerLeaseReleaseAfterCompletion(lease);
    }
    UUID spaceId =
        chatSpaceAccess.lockWritablePlacement(actorUserId, ItemKind.CANVAS, canvasId).spaceId();
    CanvasDocument document = persistence.requireDocumentForUpdate(canvasId);
    NodeRecord node =
        canvasStore
            .lockNode(canvasId, nodeId)
            .orElseThrow(() -> CanvasFunctionRunErrors.notFound("Canvas Function node not found"));
    if (node.function() == null) {
      throw DomainException.validation("nodeId", "node must be a Canvas Function");
    }
    CanvasFunctionRun existing = runRepository.findByNodeIdForUpdate(nodeId).orElse(null);
    // 在行锁下确认精确重放；返回已接受结果，无需查询目录、校验版本或重新提交。
    if (existing != null && existing.requestId().equals(validatedRequestId)) {
      if (!actorUserId.equals(existing.actorUserId())) {
        throw CanvasFunctionRunErrors.conflict("requestId belongs to another FunctionRun actor");
      }
      return new CanvasFunctionStartResult(existing, false);
    }
    if (lease == null) {
      throw CanvasFunctionRunErrors.conflict("FunctionRun changed concurrently");
    }
    if (existing != null
        && (existing.status() == CanvasFunctionRunStatus.READY
            || existing.status() == CanvasFunctionRunStatus.RUNNING
            || existing.status() == CanvasFunctionRunStatus.UNKNOWN)) {
      throw CanvasFunctionRunErrors.conflict(
          "another requestId is already active or awaiting verification for this node");
    }
    CanvasFunctionFrozenRun frozen =
        freeze(canvasId, spaceId, node, validatedRequestId, expectedVersion, lease);
    CanvasFunctionRun ready = readyRun(nodeId, validatedRequestId, actorUserId, frozen);
    if (existing != null) {
      releaseRun(canvasId, nodeId, existing.requestId(), List.of());
    }
    if (existing == null) {
      runRepository.insertReady(ready);
    } else if (!runRepository.replaceTerminalWithReady(ready)) {
      throw CanvasFunctionRunErrors.conflict("terminal FunctionRun was replaced concurrently");
    }
    // pin 引用真实 Run 行，必须在其之后写入，才能由 fk_canvas_pin_run 保证 pin 不会脱离 Run 存活。
    // 这里只 pin 已存在的输入资源：预分配的输出目标此时还没有 Resource 行，OUTPUT pin 由物化事务与 Resource 同事务写入。
    refRepository.addAll(
        CanvasFunctionRunPlan.inputPins(canvasId, nodeId, ready.requestId(), frozen.manifest()));
    persistence.bumpVersion(document);
    return new CanvasFunctionStartResult(ready, true);
  }

  /**
   * 在这一次目录租用内冻结定义、校验版本围栏、构造 {@code PENDING} 提交事实并做 preflight。
   *
   * <p>租用注册到事务 {@code afterCompletion} 后一直持有，因此 preflight 与冻结计划始终锚定同一目录实例；整个启动只取一次租用。
   */
  private CanvasFunctionFrozenRun freeze(
      UUID canvasId,
      UUID spaceId,
      NodeRecord node,
      UUID validatedRequestId,
      CanvasFunctionVersion expectedVersion,
      PluginCanvasFunctionCatalogSource.Lease lease) {
    // 版本围栏：函数已被停用或移除、或定义与客户端看到的不一致，都是版本冲突；先于 pin、Run 写入与任何外部请求。
    CanvasFunctionCatalog.RegisteredFunction registered =
        lease
            .catalog()
            .find(node.function().name())
            .orElseThrow(() -> CanvasFunctionRunErrors.conflict(CATALOG_CHANGED_MESSAGE));
    CanvasFunctionBinding binding = lease.bind(registered);
    CanvasFunctionDefinition definition = binding.definition();
    requireExpectedFingerprint(definition, expectedVersion);
    registered.requireAvailable();
    CanvasFunctionAdapter adapter = registered.adapter();
    JsonObject args = argsCodec.decode(node.function().argsJson(), definition);
    List<CanvasFunctionFrozenReference> manifest =
        plan.freezeManifest(canvasId, node.function().name(), args, definition.referencePolicy());
    List<CanvasFunctionFrozenOutput> frozenOutputs =
        CanvasFunctionRunPlan.freezeOutputs(node.name(), definition);
    CanvasFunctionFrozenRun frozen =
        new CanvasFunctionFrozenRun(
            canvasId,
            spaceId,
            node.id(),
            node.name(),
            validatedRequestId,
            binding,
            args,
            manifest,
            frozenOutputs,
            CanvasFunctionSubmitState.PENDING,
            "QUEUED",
            Map.of());
    adapter.preflight(frozen);
    return frozen;
  }

  /** 客户端看到的函数定义必须与即将执行的定义一致，失败给固定 409 消息。 */
  private static void requireExpectedFingerprint(
      CanvasFunctionDefinition definition, CanvasFunctionVersion expectedVersion) {
    if (!expectedVersion
        .definitionFingerprint()
        .equals(CanvasFunctionCatalog.definitionFingerprint(definition))) {
      throw CanvasFunctionRunErrors.conflict(CATALOG_CHANGED_MESSAGE);
    }
  }

  /** 注册成功后由事务负责释放租用；提交与回滚之前都保持同一冻结目录可用。 */
  private static void registerLeaseReleaseAfterCompletion(
      PluginCanvasFunctionCatalogSource.Lease lease) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      lease.close();
      throw new IllegalStateException(
          "Canvas Function start must run inside an active transaction so the catalog lease is held"
              + " until afterCompletion");
    }
    try {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
              lease.close();
            }
          });
    } catch (RuntimeException | Error error) {
      // 尚未转交事务；释放失败不得遮蔽原始异常。
      try (lease) {
        throw error;
      }
    }
  }

  /** READY 行：冻结计划决定 stage 与 stateJson，attempt 从 0 开始。 */
  private CanvasFunctionRun readyRun(
      UUID nodeId, UUID validatedRequestId, UUID actorUserId, CanvasFunctionFrozenRun frozen) {
    Instant now = clock.instant();
    return new CanvasFunctionRun(
        nodeId,
        validatedRequestId,
        actorUserId,
        users.currentAuthorizationEpoch(),
        CanvasFunctionRunStatus.READY,
        0,
        frozen.stage(),
        stateCodec.initial(frozen),
        null,
        now,
        now);
  }

  /**
   * 在外部提交前持久化提交意图。
   *
   * <p>之后任何崩溃都会让 Run 以 {@code SUBMITTING} 恢复，从而进入人工核查路径，绝不会被自动重新提交。
   */
  @Transactional
  public CanvasFunctionFrozenRun beginSubmit(CanvasFunctionFrozenRun run, UUID leaseToken) {
    return advanceSubmit(run, leaseToken, CanvasFunctionSubmitState.SUBMITTING, run.adapterState());
  }

  /** 外部任务已创建：把查询它所需的 adapter state 与 {@code SUBMITTED} 一起落库，恢复时只查询原任务。 */
  @Transactional
  public CanvasFunctionFrozenRun confirmSubmitted(
      CanvasFunctionFrozenRun run, Map<String, Object> adapterState, UUID leaseToken) {
    return advanceSubmit(run, leaseToken, CanvasFunctionSubmitState.SUBMITTED, adapterState);
  }

  /** 将活跃 Run 收敛为 CANCELLED，并清理未挂接输出和本次 Run 的 pin。 */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public CanvasFunctionRun cancel(
      UUID canvasId, UUID nodeId, String requestId, StudioPrincipal principal) {
    Objects.requireNonNull(canvasId, "canvasId");
    Objects.requireNonNull(nodeId, "nodeId");
    UUID validatedRequestId = CanvasFunctionRequestIds.validate(requestId);
    chatSpaceAccess.lockVisiblePlacement(principal.userId(), ItemKind.CANVAS, canvasId);
    CanvasDocument document = persistence.requireDocumentForUpdate(canvasId);
    canvasStore
        .lockNode(canvasId, nodeId)
        .orElseThrow(() -> CanvasFunctionRunErrors.notFound("Canvas Function node not found"));
    CanvasFunctionRun current =
        runRepository
            .findByNodeIdForUpdate(nodeId)
            .orElseThrow(() -> CanvasFunctionRunErrors.notFound("Canvas Function run not found"));
    if (!current.requestId().equals(validatedRequestId)) {
      throw CanvasFunctionRunErrors.conflict("requestId does not match the current FunctionRun");
    }
    requireRunActor(current, principal);
    if (current.status() == CanvasFunctionRunStatus.UNKNOWN) {
      throw CanvasFunctionRunErrors.conflict("UNKNOWN FunctionRun must be resolved, not cancelled");
    }
    if (current.status() != CanvasFunctionRunStatus.READY
        && current.status() != CanvasFunctionRunStatus.RUNNING) {
      return current;
    }
    CanvasFunctionFrozenRun frozen = persistence.decode(current);
    if (frozen.submitState() == CanvasFunctionSubmitState.SUBMITTING) {
      return stopActive(
          document,
          current,
          frozen,
          CanvasFunctionRunStatus.UNKNOWN,
          "external submission outcome is unknown; manual verification required");
    }
    return stopActive(document, current, frozen, CanvasFunctionRunStatus.CANCELLED, null);
  }

  /**
   * 人工核查 UNKNOWN Run 后解除：继续查询原任务，或确认失败/放弃。
   *
   * <p>原 Actor 失权时，仍可编辑画布的成员只能记录终态。RESUME 只推进到 {@code SUBMITTED} 并重新进入 READY，不会重新提交外部任务。
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public CanvasFunctionRun resolve(
      UUID canvasId,
      UUID nodeId,
      String requestId,
      CanvasFunctionUnknownResolution resolution,
      String verification,
      StudioPrincipal principal) {
    Objects.requireNonNull(canvasId, "canvasId");
    Objects.requireNonNull(nodeId, "nodeId");
    if (resolution == null) {
      throw DomainException.validation("resolution", "resolution is required");
    }
    UUID validatedRequestId = CanvasFunctionRequestIds.validate(requestId);
    String validatedVerification = CanvasFunctionRunTexts.validateVerification(verification);
    chatSpaceAccess.lockVisiblePlacement(principal.userId(), ItemKind.CANVAS, canvasId);
    CanvasDocument document = persistence.requireDocumentForUpdate(canvasId);
    canvasStore
        .lockNode(canvasId, nodeId)
        .orElseThrow(() -> CanvasFunctionRunErrors.notFound("Canvas Function node not found"));
    CanvasFunctionRun current =
        runRepository
            .findByNodeIdForUpdate(nodeId)
            .orElseThrow(() -> CanvasFunctionRunErrors.notFound("Canvas Function run not found"));
    if (!current.requestId().equals(validatedRequestId)) {
      throw CanvasFunctionRunErrors.conflict("requestId does not match the current FunctionRun");
    }
    if (current.status() != CanvasFunctionRunStatus.UNKNOWN) {
      throw CanvasFunctionRunErrors.conflict("only an UNKNOWN FunctionRun can be resolved");
    }
    // 成员变更与当前放置锁互斥；在 Run 锁内回读原 Actor 当前资格，不依赖撤权原因。
    if (resolution == CanvasFunctionUnknownResolution.RESUME
        || (!current.actorUserId().equals(principal.userId())
            && actorVisible(canvasId, current.actorUserId()))) {
      requireRunActor(current, principal);
    }
    if (resolution == CanvasFunctionUnknownResolution.RESUME
        && (ACTOR_REVOKED.equals(current.error())
            || users
                .availability(Set.of(current.actorUserId()), false)
                .revokes(current.authorizationEpoch()))) {
      throw CanvasFunctionRunErrors.conflict("revoked FunctionRun cannot be resumed");
    }
    CanvasFunctionFrozenRun frozen = persistence.decode(current);
    return switch (resolution) {
      case RESUME -> resumeUnknown(document, current, frozen);
      case FAILED -> resolveUnknownTerminal(
          document, current, frozen, CanvasFunctionRunStatus.FAILED, validatedVerification);
      case CANCELLED -> resolveUnknownTerminal(
          document, current, frozen, CanvasFunctionRunStatus.CANCELLED, validatedVerification);
    };
  }

  /**
   * 写入运行阶段快照。
   *
   * <p>文档、节点或租约不再匹配时抛出 {@link CanvasFunctionInternalCancellation}，通知当前 Worker 停止写回。
   */
  @Transactional
  public CanvasFunctionFrozenRun checkpoint(
      UUID canvasId,
      UUID nodeId,
      UUID requestId,
      UUID leaseToken,
      String stage,
      Map<String, Object> adapterState) {
    Objects.requireNonNull(canvasId, "canvasId");
    Objects.requireNonNull(nodeId, "nodeId");
    Objects.requireNonNull(requestId, "requestId");
    Objects.requireNonNull(leaseToken, "leaseToken");
    Objects.requireNonNull(stage, "stage");
    Objects.requireNonNull(adapterState, "adapterState");
    lockActorAccess(canvasId, nodeId, requestId);
    CanvasDocument document = persistence.requireDocumentForUpdate(canvasId);
    persistence.requireLiveFunctionNode(canvasId, nodeId);
    CanvasFunctionRun current = persistence.requireClaim(nodeId, requestId, leaseToken);
    CanvasFunctionFrozenRun next =
        stateCodec.checkpoint(persistence.decode(current), stage, adapterState);
    persistence.persistRunningState(current, next, leaseToken);
    persistence.bumpVersion(document);
    return next;
  }

  /** 外部任务的提交或结果不明：收敛为 UNKNOWN，保留 pin 与冻结计划，退出自动调度。 */
  @Transactional
  public boolean markUnknown(UUID nodeId, UUID requestId, UUID leaseToken, String reason) {
    Objects.requireNonNull(nodeId, "nodeId");
    Objects.requireNonNull(requestId, "requestId");
    String validatedReason = CanvasFunctionRunTexts.validateUnknownReason(reason);
    CanvasFunctionRun observed = runRepository.findByNodeId(nodeId).orElse(null);
    if (!persistence.matchesClaim(observed, requestId, leaseToken)) {
      return false;
    }
    CanvasFunctionFrozenRun observedFrozen = persistence.decode(observed);
    CanvasDocument document = canvasStore.lockDocument(observedFrozen.canvasId()).orElse(null);
    if (document == null || !persistence.functionNodePresent(observedFrozen.canvasId(), nodeId)) {
      return false;
    }
    CanvasFunctionRun current = runRepository.findByNodeIdForUpdate(nodeId).orElse(null);
    if (!persistence.matchesClaim(current, requestId, leaseToken)) {
      return false;
    }
    CanvasFunctionFrozenRun frozen = persistence.decode(current);
    CanvasFunctionFrozenRun unknown =
        stateCodec.transition(frozen, frozen.submitState(), "UNKNOWN", frozen.adapterState());
    CanvasFunctionRun terminal =
        persistence.terminal(current, CanvasFunctionRunStatus.UNKNOWN, unknown, validatedReason);
    if (!runRepository.markUnknown(terminal, leaseToken)) {
      throw new IllegalStateException("FunctionRun UNKNOWN CAS failed after row lock");
    }
    // UNKNOWN 保留本次 pin 与预分配目标：自动调度已退出，未核查前不能按普通失败清理。
    persistence.bumpVersion(document);
    return true;
  }

  /**
   * 将 Run 收敛为 SUCCEEDED。
   *
   * <p>输出必须是启动时预分配的目标资源，且媒体类型与冻结函数定义一致；发布是原子的，不允许部分数组。
   */
  @Transactional
  public boolean completeSuccess(
      CanvasFunctionFrozenRun frozen, UUID leaseToken, List<UUID> orderedResourceIds) {
    Objects.requireNonNull(frozen, "frozen");
    if (!orderedResourceIds.equals(frozen.outputResourceIds())) {
      throw new IllegalArgumentException(
          "adapter result must equal the frozen output plan, in order");
    }
    lockActorAccess(frozen.canvasId(), frozen.nodeId(), frozen.requestId());
    CanvasDocument document = persistence.requireDocumentForUpdate(frozen.canvasId());
    NodeRecord node = canvasStore.lockNode(frozen.canvasId(), frozen.nodeId()).orElse(null);
    if (node == null || node.function() == null) {
      return false;
    }
    CanvasFunctionRun current = runRepository.findByNodeIdForUpdate(frozen.nodeId()).orElse(null);
    if (!persistence.matchesClaim(current, frozen.requestId(), leaseToken)) {
      return false;
    }
    for (CanvasFunctionFrozenOutput planned : frozen.outputs()) {
      outputs.requireMaterializedOutput(frozen, planned);
    }
    lockReplacedBlobs(frozen, orderedResourceIds);
    resourceLifecycle.replaceOwnedWithTargets(
        frozen.canvasId(), frozen.nodeId(), orderedResourceIds);
    CanvasFunctionFrozenRun succeeded =
        stateCodec.transition(frozen, frozen.submitState(), "SUCCEEDED", frozen.adapterState());
    CanvasFunctionRun terminal =
        persistence.terminal(current, CanvasFunctionRunStatus.SUCCEEDED, succeeded, null);
    if (!runRepository.transitionTerminal(terminal, leaseToken)) {
      throw new IllegalStateException("FunctionRun success CAS failed after row lock");
    }
    resourceLifecycle.releaseRunPins(frozen.canvasId(), frozen.nodeId(), frozen.requestId());
    persistence.bumpVersion(document);
    return true;
  }

  /** 在租约仍有效时将 Run 收敛为 FAILED，并清理未挂接输出和本次 Run 的 pin。 */
  @Transactional
  public boolean failIfRunning(UUID nodeId, UUID requestId, UUID leaseToken, String error) {
    Objects.requireNonNull(nodeId, "nodeId");
    Objects.requireNonNull(requestId, "requestId");
    CanvasFunctionRun observed = runRepository.findByNodeId(nodeId).orElse(null);
    if (!persistence.matchesClaim(observed, requestId, leaseToken)) {
      return false;
    }
    Availability actor = users.availability(Set.of(observed.actorUserId()), true);
    CanvasFunctionFrozenRun observedFrozen = persistence.decode(observed);
    CanvasDocument document = canvasStore.lockDocument(observedFrozen.canvasId()).orElse(null);
    if (document == null || !persistence.functionNodePresent(observedFrozen.canvasId(), nodeId)) {
      return false;
    }
    CanvasFunctionRun current = runRepository.findByNodeIdForUpdate(nodeId).orElse(null);
    if (!persistence.matchesClaim(current, requestId, leaseToken)) {
      return false;
    }
    CanvasFunctionFrozenRun frozen = persistence.decode(current);
    if (actor.revokes(current.authorizationEpoch())
        || !actorVisible(frozen.canvasId(), current.actorUserId())) {
      stopRevoked(document, current, frozen);
      return true;
    }
    if (frozen.submitState() == CanvasFunctionSubmitState.PENDING) {
      stopLinkedPromptTask(current);
    }
    CanvasFunctionFrozenRun failed =
        stateCodec.transition(frozen, frozen.submitState(), "FAILED", frozen.adapterState());
    CanvasFunctionRun terminal =
        persistence.terminal(current, CanvasFunctionRunStatus.FAILED, failed, error);
    if (!runRepository.transitionTerminal(terminal, leaseToken)) {
      throw new IllegalStateException("FunctionRun failure CAS failed after row lock");
    }
    releaseRun(frozen.canvasId(), frozen.nodeId(), frozen.requestId(), frozen.outputResourceIds());
    persistence.bumpVersion(document);
    return true;
  }

  /** 推进外部提交事实；CAS 与 checkpoint 一致，旧租约只能得到内部取消。 */
  private CanvasFunctionFrozenRun advanceSubmit(
      CanvasFunctionFrozenRun run,
      UUID leaseToken,
      CanvasFunctionSubmitState nextState,
      Map<String, Object> adapterState) {
    Objects.requireNonNull(run, "run");
    Objects.requireNonNull(leaseToken, "leaseToken");
    Objects.requireNonNull(nextState, "nextState");
    Objects.requireNonNull(adapterState, "adapterState");
    lockActorAccess(run.canvasId(), run.nodeId(), run.requestId());
    CanvasDocument document = persistence.requireDocumentForUpdate(run.canvasId());
    persistence.requireLiveFunctionNode(run.canvasId(), run.nodeId());
    CanvasFunctionRun current = persistence.requireClaim(run.nodeId(), run.requestId(), leaseToken);
    CanvasFunctionFrozenRun observed = persistence.decode(current);
    if (observed.submitState() != CanvasFunctionSubmitState.PENDING
        && nextState == CanvasFunctionSubmitState.SUBMITTING) {
      throw new IllegalStateException("submit intent must be persisted once per FunctionRun");
    }
    if (observed.submitState() != CanvasFunctionSubmitState.SUBMITTING
        && nextState == CanvasFunctionSubmitState.SUBMITTED) {
      throw new IllegalStateException("submission must be confirmed only after its intent");
    }
    CanvasFunctionFrozenRun next =
        stateCodec.transition(observed, nextState, nextState.name(), adapterState);
    persistence.persistRunningState(current, next, leaseToken);
    persistence.bumpVersion(document);
    return next;
  }

  private static void requireRunActor(CanvasFunctionRun run, StudioPrincipal principal) {
    if (!run.actorUserId().equals(principal.userId())) {
      throw CanvasFunctionRunErrors.conflict("only the FunctionRun actor can change its execution");
    }
  }

  /** 权威回读：通知只是提示，不能替代恢复和轮询时的资格检查。 */
  public boolean actorEligible(UUID canvasId, CanvasFunctionRun run) {
    return actorVisible(canvasId, run.actorUserId())
        && !users.availability(Set.of(run.actorUserId()), false).revokes(run.authorizationEpoch());
  }

  private boolean actorVisible(UUID canvasId, UUID actorUserId) {
    return chatSpaceAccess.visiblePlacement(actorUserId, ItemKind.CANVAS, canvasId).isPresent();
  }

  /** 在提交意图、检查点和交付事务内按 P2b 锁序先锁资格，再锁 Canvas。 */
  private void lockActorAccess(UUID canvasId, UUID nodeId, UUID requestId) {
    CanvasFunctionRun observed = runRepository.findByNodeId(nodeId).orElse(null);
    if (observed == null || !requestId.equals(observed.requestId())) {
      throw new CanvasFunctionInternalCancellation("FunctionRun was replaced");
    }
    try {
      chatSpaceAccess.lockVisiblePlacement(observed.actorUserId(), ItemKind.CANVAS, canvasId);
    } catch (DomainException denied) {
      throw new CanvasFunctionInternalCancellation(ACTOR_REVOKED);
    }
    if (users
        .availability(Set.of(observed.actorUserId()), false)
        .revokes(observed.authorizationEpoch())) {
      throw new CanvasFunctionInternalCancellation(ACTOR_REVOKED);
    }
  }

  /** Stable Canvas request identity shared by batch discovery, stop-intent and Work cleanup. */
  public record RunTarget(UUID canvasId, UUID nodeId, UUID requestId) {}

  /** Find actor runs, optionally restricted by the space frozen when each run was accepted. */
  @Transactional(readOnly = true)
  public List<RunTarget> findRevokedRuns(UUID actorId, @Nullable UUID spaceId) {
    return runRepository.findRevokedRuns(actorId, spaceId).stream()
        .map(target -> new RunTarget(target.canvasId(), target.nodeId(), target.requestId()))
        .toList();
  }

  /** Find active Canvas requests in the selected spaces whose prompt task thread is revoked. */
  @Transactional(readOnly = true)
  public List<RunTarget> findRevokedPromptRuns(Collection<UUID> spaces, Set<UUID> activeRoots) {
    if (spaces.isEmpty() || activeRoots.isEmpty()) {
      return List.of();
    }
    return runRepository.findActiveRuns(spaces).stream()
        .filter(
            target ->
                activeRoots.contains(
                    PluginPromptTaskService.taskId(
                        new PluginPromptTaskOrigin(target.nodeId(), target.requestId()))))
        .map(target -> new RunTarget(target.canvasId(), target.nodeId(), target.requestId()))
        .toList();
  }

  /**
   * Lock both direct and prompt-derived Canvas targets in document → node → Run order, then
   * revalidate exact request/status and prompt roots before writing the Run stop intents.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public List<RunTarget> stopRevokedRuns(
      Collection<RunTarget> directTargets,
      Map<RunTarget, UUID> derivedTargets,
      Supplier<Set<UUID>> stillRevokedPromptRoots,
      @Nullable UUID disabledAccount) {
    Objects.requireNonNull(directTargets, "directTargets");
    Objects.requireNonNull(derivedTargets, "derivedTargets");
    Objects.requireNonNull(stillRevokedPromptRoots, "stillRevokedPromptRoots");

    Set<RunTarget> candidates = new HashSet<>(directTargets);
    candidates.addAll(derivedTargets.keySet());
    if (candidates.isEmpty()) {
      return List.of();
    }

    // Hold the triggering account stable before taking any Canvas locks (same order as start).
    Availability account =
        disabledAccount == null ? null : users.availability(Set.of(disabledAccount), true);

    Map<UUID, CanvasDocument> documents = new HashMap<>();
    candidates.stream()
        .map(RunTarget::canvasId)
        .distinct()
        .sorted(UuidOrder.COMPARATOR)
        .forEach(
            canvasId ->
                canvasStore
                    .lockDocument(canvasId)
                    .ifPresent(document -> documents.put(canvasId, document)));

    List<RunTarget> lockedTargets =
        candidates.stream()
            .filter(target -> documents.containsKey(target.canvasId()))
            .sorted(
                Comparator.comparing(RunTarget::canvasId, UuidOrder.COMPARATOR)
                    .thenComparing(RunTarget::nodeId, UuidOrder.COMPARATOR))
            .filter(target -> canvasStore.lockNode(target.canvasId(), target.nodeId()).isPresent())
            .toList();

    Map<RunTarget, CanvasFunctionRun> activeRuns = new HashMap<>();
    for (RunTarget target : lockedTargets) {
      CanvasFunctionRun current = runRepository.findByNodeIdForUpdate(target.nodeId()).orElse(null);
      if (current != null
          && target.requestId().equals(current.requestId())
          && (account == null || account.revokes(current.authorizationEpoch()))
          && (current.status() == CanvasFunctionRunStatus.READY
              || current.status() == CanvasFunctionRunStatus.RUNNING
              || current.status() == CanvasFunctionRunStatus.UNKNOWN)) {
        activeRuns.put(target, current);
      }
    }

    Set<UUID> survivingPromptRoots = Set.of();
    boolean hasActiveDerivedTargets =
        activeRuns.keySet().stream().anyMatch(derivedTargets::containsKey);
    if (hasActiveDerivedTargets) {
      survivingPromptRoots = Objects.requireNonNull(stillRevokedPromptRoots.get(), "prompt roots");
    }

    List<RunTarget> stopped = new ArrayList<>();
    Map<RunTarget, List<UUID>> failedOutputs = new LinkedHashMap<>();
    Set<UUID> changedCanvases = new HashSet<>();
    for (RunTarget target : lockedTargets) {
      CanvasFunctionRun current = activeRuns.get(target);
      if (current == null) {
        continue;
      }
      boolean direct =
          directTargets.contains(target)
              && (disabledAccount == null || disabledAccount.equals(current.actorUserId()));
      UUID promptRoot = derivedTargets.get(target);
      if (!direct && (promptRoot == null || !survivingPromptRoots.contains(promptRoot))) {
        continue;
      }
      if (current.status() == CanvasFunctionRunStatus.UNKNOWN
          && ACTOR_REVOKED.equals(current.error())) {
        stopped.add(target);
        continue;
      }

      CanvasFunctionFrozenRun frozen = persistence.decode(current);
      CanvasFunctionRunStatus status =
          current.status() == CanvasFunctionRunStatus.UNKNOWN
                  || frozen.submitState() != CanvasFunctionSubmitState.PENDING
              ? CanvasFunctionRunStatus.UNKNOWN
              : CanvasFunctionRunStatus.FAILED;
      CanvasFunctionRun terminal = stopRevokedRun(current, frozen, status);
      if (!runRepository.stopRevoked(terminal)) {
        throw new IllegalStateException("FunctionRun revocation stop failed after row lock");
      }
      if (status == CanvasFunctionRunStatus.FAILED) {
        failedOutputs.put(target, frozen.outputResourceIds());
      }
      stopped.add(target);
      changedCanvases.add(target.canvasId());
    }
    releaseRuns(failedOutputs);

    changedCanvases.stream()
        .sorted(UuidOrder.COMPARATOR)
        .forEach(canvasId -> persistence.bumpVersion(documents.get(canvasId)));
    return List.copyOf(stopped);
  }

  /** Delete revoked runs' queue rows only after the caller has completed Harness revocation. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void deleteRevokedWork(Collection<RunTarget> targets) {
    for (RunTarget target : targets) {
      runRepository.deleteWork(target.nodeId());
    }
  }

  /** 系统停止不生成用户 principal，也不调用外部插件；重复提示和过期 requestId 无效。 */
  @Transactional
  public void stopIfRevoked(UUID canvasId, UUID nodeId, UUID requestId) {
    CanvasFunctionRun observed = runRepository.findByNodeId(nodeId).orElse(null);
    if (!activeRequest(observed, requestId)) {
      return;
    }
    Availability actor = users.availability(Set.of(observed.actorUserId()), true);
    if (!actor.revokes(observed.authorizationEpoch())
        && actorVisible(canvasId, observed.actorUserId())) {
      return;
    }
    CanvasDocument document = canvasStore.lockDocument(canvasId).orElse(null);
    if (document == null || !persistence.functionNodePresent(canvasId, nodeId)) {
      return;
    }
    CanvasFunctionRun current = runRepository.findByNodeIdForUpdate(nodeId).orElse(null);
    if (activeRequest(current, requestId)
        && observed.actorUserId().equals(current.actorUserId())
        && (actor.revokes(current.authorizationEpoch())
            || !actorVisible(canvasId, current.actorUserId()))) {
      stopRevoked(document, current, persistence.decode(current));
    }
  }

  private static boolean activeRequest(CanvasFunctionRun run, UUID requestId) {
    return run != null
        && run.requestId().equals(requestId)
        && (run.status() == CanvasFunctionRunStatus.READY
            || run.status() == CanvasFunctionRunStatus.RUNNING);
  }

  private void stopLinkedPromptTask(CanvasFunctionRun current) {
    PluginPromptTasks tasks = promptTasks.getIfAvailable();
    if (tasks != null) {
      tasks.stop(new PluginPromptTaskOrigin(current.nodeId(), current.requestId()));
    }
  }

  private CanvasFunctionRun stopRevokedRun(
      CanvasFunctionRun current, CanvasFunctionFrozenRun frozen, CanvasFunctionRunStatus status) {
    CanvasFunctionFrozenRun stopped =
        stateCodec.transition(frozen, frozen.submitState(), status.name(), frozen.adapterState());
    return persistence.terminal(current, status, stopped, ACTOR_REVOKED);
  }

  private CanvasFunctionRun stopRevoked(
      CanvasDocument document, CanvasFunctionRun current, CanvasFunctionFrozenRun frozen) {
    CanvasFunctionRunStatus status =
        frozen.submitState() == CanvasFunctionSubmitState.PENDING
            ? CanvasFunctionRunStatus.FAILED
            : CanvasFunctionRunStatus.UNKNOWN;
    return stopActive(document, current, frozen, status, ACTOR_REVOKED);
  }

  private CanvasFunctionRun stopActive(
      CanvasDocument document,
      CanvasFunctionRun current,
      CanvasFunctionFrozenRun frozen,
      CanvasFunctionRunStatus status,
      String reason) {
    stopLinkedPromptTask(current);
    CanvasFunctionFrozenRun stopped =
        stateCodec.transition(frozen, frozen.submitState(), status.name(), frozen.adapterState());
    CanvasFunctionRun result = persistence.terminal(current, status, stopped, reason);
    if (!runRepository.stopActive(result)) {
      throw new IllegalStateException("FunctionRun stop CAS failed after row lock");
    }
    if (status != CanvasFunctionRunStatus.UNKNOWN) {
      releaseRun(document.id(), current.nodeId(), current.requestId(), frozen.outputResourceIds());
    }
    persistence.bumpVersion(document);
    return result;
  }

  private CanvasFunctionRun resumeUnknown(
      CanvasDocument document, CanvasFunctionRun current, CanvasFunctionFrozenRun frozen) {
    CanvasFunctionFrozenRun resumed =
        stateCodec.transition(
            frozen, CanvasFunctionSubmitState.SUBMITTED, "SUBMITTED", frozen.adapterState());
    Instant now = clock.instant();
    CanvasFunctionRun ready =
        new CanvasFunctionRun(
            current.nodeId(),
            current.requestId(),
            current.actorUserId(),
            current.authorizationEpoch(),
            CanvasFunctionRunStatus.READY,
            current.attempt(),
            resumed.stage(),
            stateCodec.encode(resumed),
            null,
            now,
            current.createdAt());
    if (!runRepository.resumeUnknown(ready)) {
      throw CanvasFunctionRunErrors.conflict("FunctionRun changed while resolving");
    }
    // RESUME 只重新调度查询原任务，pin 与预分配目标保持不动。
    persistence.bumpVersion(document);
    return ready;
  }

  private CanvasFunctionRun resolveUnknownTerminal(
      CanvasDocument document,
      CanvasFunctionRun current,
      CanvasFunctionFrozenRun frozen,
      CanvasFunctionRunStatus status,
      String verification) {
    CanvasFunctionFrozenRun resolved =
        stateCodec.transition(frozen, frozen.submitState(), status.name(), frozen.adapterState());
    CanvasFunctionRun terminal = persistence.terminal(current, status, resolved, verification);
    if (!runRepository.resolveUnknownTerminal(terminal)) {
      throw CanvasFunctionRunErrors.conflict("FunctionRun changed while resolving");
    }
    releaseRun(frozen.canvasId(), frozen.nodeId(), frozen.requestId(), frozen.outputResourceIds());
    persistence.bumpVersion(document);
    return terminal;
  }

  private void releaseRun(
      UUID canvasId, UUID nodeId, UUID requestId, List<UUID> outputResourceIds) {
    releaseRuns(Map.of(new RunTarget(canvasId, nodeId, requestId), outputResourceIds));
  }

  /** 释放一组 Run 的 pin 与未挂接输出；多个 Run 可能共享资源，因此先汇总全部可回收 Blob 再一次锁定。 */
  private void releaseRuns(Map<RunTarget, List<UUID>> outputsByRun) {
    Map<UUID, List<CanvasFunctionResourcePin>> pins = new HashMap<>();
    Map<UUID, Set<UUID>> outputs = new HashMap<>();
    outputsByRun.forEach(
        (run, resourceIds) -> {
          pins.computeIfAbsent(run.canvasId(), ignored -> new ArrayList<>())
              .addAll(refRepository.findByRun(run.canvasId(), run.nodeId(), run.requestId()));
          outputs.computeIfAbsent(run.canvasId(), ignored -> new HashSet<>()).addAll(resourceIds);
        });
    Set<UUID> blobIds = new HashSet<>();
    pins.forEach(
        (canvasId, released) ->
            blobIds.addAll(
                resourceLifecycle.reclaimableBlobIds(canvasId, released, outputs.get(canvasId))));
    resourceLifecycle.lockBlobs(blobIds);
    outputsByRun.forEach(
        (run, resourceIds) -> {
          resourceLifecycle.releaseRunPins(run.canvasId(), run.nodeId(), run.requestId());
          resourceLifecycle.discardUnownedTargets(run.canvasId(), resourceIds);
        });
  }

  /** 发布会替换节点原有资源并释放本次 Run 的 pin；即将挂接的输出仍被持有。 */
  private void lockReplacedBlobs(CanvasFunctionFrozenRun frozen, List<UUID> targetResourceIds) {
    List<CanvasFunctionResourcePin> released =
        refRepository.findByRun(frozen.canvasId(), frozen.nodeId(), frozen.requestId()).stream()
            .filter(pin -> !targetResourceIds.contains(pin.resourceId()))
            .toList();
    List<UUID> replaced =
        resourceRepository.findByOwnerNode(frozen.canvasId(), frozen.nodeId()).stream()
            .map(CanvasResource::id)
            .toList();
    resourceLifecycle.lockBlobs(
        resourceLifecycle.reclaimableBlobIds(frozen.canvasId(), released, replaced));
  }
}
