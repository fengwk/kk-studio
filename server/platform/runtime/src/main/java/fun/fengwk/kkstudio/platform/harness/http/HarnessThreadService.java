package fun.fengwk.kkstudio.platform.harness.http;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.SetThreadYoloCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalModelDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalModelsDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalRuntimeCapabilitiesDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessManualCompactionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUsageCostDTO;
import fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentContentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalCompactionTarget;
import fun.fengwk.kkstudio.platform.harness.local.LocalRuntimeCapabilityProjection;
import fun.fengwk.kkstudio.platform.harness.local.LocalSubagentQuery;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;
import fun.fengwk.kkstudio.platform.harness.thread.query.EnvironmentWaitProjectionService;
import fun.fengwk.kkstudio.platform.harness.thread.query.UsageCostProjectionService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Thread 控制面的应用编排：快照读取时投影费用与环境等待，人工写入只允许执行根并在写后回读权威快照。
 *
 * <p>Controller 只负责 HTTP 形状；这里的每个方法都以 Runtime 的 durable 结果为准，不缓存、不推测状态。
 */
@Service
public class HarnessThreadService {

  private final HarnessRuntime runtime;
  private final UsageCostProjectionService usageCostProjectionService;
  private final EnvironmentWaitProjectionService environmentWaitProjectionService;
  private final HarnessThreadTreeActorQuery treeActorQuery;
  private final HarnessVisibility visibility;
  private final HarnessTurnAuthorization turnAuthorization;
  private final AgentRuntimeReader catalogAgents;
  private final HarnessResponseCatalog responseCatalog;
  private final HarnessTurnSubmissionService turnSubmission;
  private final LocalRuntimeCapabilityProjection localCapabilities;
  private final EnvironmentHostQueries hostQueries;
  private final LocalSubagentQuery localSubagents;
  private final ThreadOperationAdmission threadOperations;
  private final TransactionTemplate reads;
  private final TransactionTemplate lockingTransactions;

  public HarnessThreadService(
      HarnessRuntime runtime,
      UsageCostProjectionService usageCostProjectionService,
      EnvironmentWaitProjectionService environmentWaitProjectionService,
      HarnessThreadTreeActorQuery treeActorQuery,
      HarnessVisibility visibility,
      HarnessTurnAuthorization turnAuthorization,
      AgentRuntimeReader catalogAgents,
      HarnessResponseCatalog responseCatalog,
      HarnessTurnSubmissionService turnSubmission,
      LocalRuntimeCapabilityProjection localCapabilities,
      EnvironmentHostQueries hostQueries,
      LocalSubagentQuery localSubagents,
      PlatformTransactionManager transactionManager,
      ThreadOperationAdmission threadOperations) {
    this.runtime = runtime;
    this.usageCostProjectionService = usageCostProjectionService;
    this.environmentWaitProjectionService = environmentWaitProjectionService;
    this.treeActorQuery = treeActorQuery;
    this.visibility = visibility;
    this.turnAuthorization = turnAuthorization;
    this.catalogAgents = catalogAgents;
    this.responseCatalog = responseCatalog;
    this.turnSubmission = turnSubmission;
    this.localCapabilities = localCapabilities;
    this.hostQueries = hostQueries;
    this.localSubagents = localSubagents;
    this.threadOperations = threadOperations;
    this.reads = new TransactionTemplate(transactionManager);
    reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    reads.setReadOnly(true);
    this.lockingTransactions = new TransactionTemplate(transactionManager);
    lockingTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** Validate a public Thread resource before registering its event subscription. */
  public void requireExistingThread(Long threadId) {
    runtime
        .findThreadState(threadId)
        .orElseThrow(() -> new IllegalArgumentException("unknown thread: " + threadId));
  }

  /** 读取一致快照；{@code afterEntryId} 为空时返回完整历史，否则返回该游标之后的增量。 */
  public HarnessThreadSnapshotDTO getSnapshot(
      StudioPrincipal actor, Long threadId, Long afterEntryId) {
    var captured =
        withVisibleThread(
            actor,
            threadId,
            () -> {
              var snapshot =
                  afterEntryId == null
                      ? runtime.getThreadSnapshot(threadId)
                      : runtime.getThreadSnapshot(threadId, afterEntryId);
              return new SnapshotWithLocal(snapshot, localCapabilities.project(snapshot));
            });
    var dto = snapshotResponse(captured.snapshot());
    dto.setLocalRuntimeCapabilities(captured.local());
    return dto;
  }

  public HarnessLocalModelsDTO getLocalModels(StudioPrincipal actor, Long threadId, Long agentId) {
    var query =
        Objects.requireNonNull(
            reads.execute(
                status -> {
                  var grant =
                      turnAuthorization
                          .readStartGrant(actor.userId(), threadId, agentId)
                          .orElseThrow(HarnessVisibility::notFound);
                  AgentRuntime agent =
                      catalogAgents.readCurrentAgent(agentId, grant.agentOwnerId());
                  if (!(agent.agent().config() instanceof AgentConfig.Local local)) {
                    throw DomainException.validation("agentId", "A Local Agent is required");
                  }
                  return new LocalModelsQuery(grant.placement(), local.runtime());
                }));
    // Resolve and query the daemon only after releasing the authorization snapshot.
    var stamp =
        hostQueries
            .ready(EnvironmentId.of(query.placement().environmentId()))
            .orElseThrow(
                () -> EnvironmentHostQueries.unavailable("Session Environment is not ready"));
    var result = hostQueries.localModels(stamp, query.runtime(), query.placement().cwd());
    var kind =
        switch (result.getKind()) {
          case OK -> HarnessLocalModelsDTO.Kind.OK;
          case UNAUTHENTICATED -> HarnessLocalModelsDTO.Kind.UNAUTHENTICATED;
          case UNSUPPORTED -> HarnessLocalModelsDTO.Kind.UNSUPPORTED;
          default -> throw EnvironmentHostQueries.unavailable(
              "Local model listing returned an invalid result");
        };
    var models =
        result.getModelsList().stream()
            .map(
                model ->
                    new HarnessLocalModelDTO(
                        model.getId(),
                        absentIfEmpty(model.getDisplayName()),
                        absentIfEmpty(model.getProviderId()),
                        absentIfEmpty(model.getProviderName()),
                        model.getEffortLevelsList(),
                        absentIfEmpty(model.getDefaultEffort()),
                        model.getIsDefault(),
                        absentIfEmpty(model.getDisabledReason())))
            .toList();
    return new HarnessLocalModelsDTO(kind, models, absentIfEmpty(result.getDetail()));
  }

  private static @Nullable String absentIfEmpty(String value) {
    return value.isEmpty() ? null : value;
  }

  private record LocalModelsQuery(TurnIdentity.Placement placement, String runtime) {}

  private ThreadSnapshot readCurrent(StudioPrincipal actor, Long threadId) {
    return withVisibleThread(actor, threadId, () -> runtime.getCurrentThreadSnapshot(threadId));
  }

  public List<HarnessThreadTreeNodeDTO> getTree(StudioPrincipal actor, Long threadId) {
    return reads.execute(
        status -> {
          visibility.requireThread(actor, threadId);
          var nodes = PublicExecutionTreeQuery.get(runtime, threadId);
          var threadIds = nodes.stream().map(node -> node.thread().id()).toList();
          var lookup =
              responseCatalog.lookup(
                  nodes.stream().map(node -> node.branchSettings()).toList(), List.of(), List.of());
          var result = HarnessRuntimeResponseMapper.toThreadTreeDtos(nodes, lookup);
          var names = treeActorQuery.agentEnvironmentNames(threadIds);
          result.forEach(
              dto ->
                  dto.setAgentEnvironmentName(
                      names.get(DecimalLongs.parsePositive(dto.getThreadId(), "threadId"))));
          return result;
        });
  }

  public List<LocalSubagentDTO> getLocalSubagents(StudioPrincipal actor, Long threadId) {
    return withVisibleThread(actor, threadId, () -> localSubagents.list(threadId));
  }

  public LocalSubagentContentDTO getLocalSubagentContent(
      StudioPrincipal actor, Long threadId, Long runId, String subagentId, long afterRevision) {
    return withVisibleThread(
        actor,
        threadId,
        () ->
            localSubagents
                .content(threadId, runId, subagentId, afterRevision)
                .orElseThrow(() -> DomainException.notFound("subagent")));
  }

  public HarnessManualCompactionDTO getCompactionAvailability(
      StudioPrincipal actor, Long threadId) {
    return reads.execute(
        status -> {
          visibility.requireThread(actor, threadId);
          if (runtime
              .findRootThreadId(threadId)
              .filter(root -> !root.equals(threadId))
              .isPresent()) {
            return disabledCompaction("EXECUTION_UNSUPPORTED");
          }
          var active = runtime.findActiveTurn(threadId).orElse(null);
          if (active != null && !actor.userId().equals(active.actorId())) {
            return disabledCompaction("EXECUTION_FORBIDDEN");
          }
          var history = active == null ? runtime.getThreadHistory(threadId) : null;
          var agentId =
              active == null
                  ? runtime.getManualCompactionAgentId(threadId).orElse(null)
                  : active.agent().agentId();
          if (agentId == null) {
            return disabledCompaction("NO_RESOLVED_CONTEXT");
          }
          var grant =
              turnAuthorization.readStartGrant(actor.userId(), threadId, agentId).orElse(null);
          if (grant == null) {
            return disabledCompaction("EXECUTION_FORBIDDEN");
          }
          CompactThreadCommand command;
          if (active != null) {
            command =
                new CompactThreadCommand.Active(
                    threadId, actor.userId(), active.controlId(), active);
          } else {
            AgentRuntime current = catalogAgents.readCurrentAgent(agentId, grant.agentOwnerId());
            var localTarget = LocalCompactionTarget.find(history.path(), threadId).orElse(null);
            if (localTarget != null) {
              if (!(current.agent().config() instanceof AgentConfig.Local)
                  || !localTarget.agent().agentId().equals(agentId)
                  || !localTarget.agent().ownerId().equals(grant.agentOwnerId())) {
                return disabledCompaction("EXECUTION_UNSUPPORTED");
              }
              command =
                  new CompactThreadCommand.Idle(
                      threadId,
                      actor.userId(),
                      history.thread().headEntryId(),
                      localTarget.agent(),
                      grant.placement(),
                      grant.spaceId(),
                      null);
            } else {
              if (!(current.agent().config() instanceof AgentConfig.Builtin)) {
                return disabledCompaction("EXECUTION_UNSUPPORTED");
              }
              command =
                  new CompactThreadCommand.Idle(
                      threadId,
                      actor.userId(),
                      history.thread().headEntryId(),
                      AgentRuntimeAdapter.ref(current),
                      grant.placement(),
                      grant.spaceId(),
                      null);
            }
          }
          return HarnessRuntimeResponseMapper.toManualCompactionDto(
              runtime.manualCompactionAvailability(command));
        });
  }

  /**
   * 同一读取事务内按输入顺序投影多份快照；结果与游标列表等长，每份仅 Entry 切片不同。
   *
   * <p>游标列表必须非 null，但允许其中元素为 null：null 返回完整历史，祖先游标返回其后增量，head 游标返回空增量，未知或非祖先游标回退为完整历史。空列表返回空列表。
   * 读取事务外按各快照的切片与 Entry 状态投影费用并合并结果，同时投影环境等待；两者均不构成该事务快照一致性的一部分。
   */
  public List<HarnessThreadSnapshotDTO> getSnapshots(Long threadId, List<Long> afterEntryIds) {
    List<SnapshotWithLocal> snapshots =
        reads.execute(
            status -> {
              var captured = runtime.getThreadSnapshots(threadId, afterEntryIds);
              if (captured.isEmpty()) {
                return List.of();
              }
              var local = localCapabilities.project(captured.getFirst());
              return captured.stream()
                  .map(snapshot -> new SnapshotWithLocal(snapshot, local))
                  .toList();
            });
    if (snapshots.isEmpty()) {
      return List.of();
    }
    var environmentNames =
        treeActorQuery.agentEnvironmentNames(
            snapshots.stream()
                .map(captured -> captured.snapshot().thread().id())
                .distinct()
                .toList());
    var lookup =
        responseCatalog.lookup(
            List.of(snapshots.getFirst().snapshot().entryState().baseSettings()),
            snapshots.stream()
                .flatMap(captured -> captured.snapshot().entrySlice().entries().stream())
                .toList(),
            childThreadIds(snapshots.stream().map(captured -> captured.snapshot()).toList()));
    Map<Long, HarnessUsageCostDTO> usageCosts = new HashMap<>();
    for (var captured : snapshots) {
      var snapshot = captured.snapshot();
      usageCosts.putAll(
          usageCostProjectionService.project(snapshot.entrySlice(), snapshot.entryState()));
    }
    List<HarnessThreadSnapshotDTO> responses = new ArrayList<>(snapshots.size());
    for (var captured : snapshots) {
      var dto = HarnessRuntimeResponseMapper.toSnapshotDto(captured.snapshot(), usageCosts, lookup);
      applyAgentEnvironment(
          dto.getThread(), environmentNames.get(captured.snapshot().thread().id()));
      dto.setLocalRuntimeCapabilities(captured.local());
      responses.add(dto);
    }
    environmentWaitProjectionService.project(responses);
    return List.copyOf(responses);
  }

  /** 显式放弃一个执行代次；与读取快照使用相同的投影语义。 */
  public HarnessThreadSnapshotDTO abandonExecution(
      StudioPrincipal actor, Long threadId, Long executionId, long expectedVersion) {
    var target =
        runtime
            .findExecutionAbandonmentTarget(threadId, executionId)
            .orElseThrow(HarnessVisibility::notFound);
    withTurnLock(
        actor,
        target.rootThreadId(),
        target.identity(),
        () -> {
          runtime.abandonExecution(threadId, executionId, actor.userId(), target, expectedVersion);
          return null;
        });
    return getSnapshot(actor, threadId, null);
  }

  /** 提交手动压缩并回读提交后的当前 Thread。 */
  public HarnessThreadCompactResultDTO compact(
      StudioPrincipal actor, HarnessRuntimeRequestMapper.ManualCompactionTarget target) {
    visibility.requireThread(actor, target.threadId());
    ManualThreadControlGuard.requireExecutionRoot(runtime, target.threadId());
    CompactThreadResult result;
    if (target.controlId() == null) {
      result =
          turnSubmission.compactIdle(
              actor.userId(), target.threadId(), target.expectedHeadEntryId());
    } else {
      TurnIdentity active =
          runtime
              .findActiveTurn(target.threadId())
              .filter(turn -> turn.controlId().equals(target.controlId()))
              .orElseThrow(
                  () -> DomainException.conflict("TURN_TARGET_INACTIVE", "turn is not active"));
      result =
          lockingTransactions.execute(
              status -> {
                turnAuthorization.lockActive(actor.userId(), target.threadId(), active);
                threadOperations.requireFree(target.threadId());
                return runtime.compactThread(
                    new CompactThreadCommand.Active(
                        target.threadId(), actor.userId(), active.controlId(), active));
              });
    }
    ThreadSnapshot currentSnapshot = readCurrent(actor, result.thread().id());
    var dto =
        HarnessRuntimeResponseMapper.toCompactResultDto(
            result, currentSnapshot, lookup(currentSnapshot));
    withAgentEnvironment(dto.getThread());
    return dto;
  }

  private static HarnessManualCompactionDTO disabledCompaction(String reason) {
    var unavailable = new HarnessManualCompactionDTO();
    unavailable.setAvailable(false);
    unavailable.setDisabledReason(reason);
    return unavailable;
  }

  /** 更新 YOLO policy 并回读权威当前 Thread。 */
  public HarnessThreadDTO updateYolo(
      StudioPrincipal actor, SetThreadYoloCommand command, @Nullable Long controlId) {
    Long threadId = command.threadId();
    ThreadState updated;
    if (controlId == null) {
      updated =
          lockingTransactions.execute(
              status -> {
                turnAuthorization.lockStart(actor.userId(), threadId);
                return runtime.setThreadYolo(threadId, actor.userId(), command.enabled());
              });
    } else {
      updated =
          withTurnLock(
              actor,
              threadId,
              runtime.requireThreadTurnIdentity(threadId, controlId),
              () -> runtime.setTurnYolo(threadId, controlId, actor.userId(), command.enabled()));
    }
    ThreadSnapshot snapshot = readCurrent(actor, updated.id());
    return withAgentEnvironment(
        HarnessRuntimeResponseMapper.toThreadDto(snapshot, lookup(snapshot)));
  }

  public void cancelJob(
      StudioPrincipal actor, Long threadId, JobSource source, String jobId, Long controlId) {
    visibility.requireThread(actor, threadId);
    runtime.cancelJob(threadId, source, jobId, actor.userId(), controlId);
  }

  /** 停止目标 Thread 与完整后代，并回读 Stop 后的权威快照。 */
  public HarnessThreadStopResultDTO stop(StudioPrincipal actor, TurnStopCommand command) {
    TurnIdentity target =
        runtime.requireThreadTurnIdentity(command.threadId(), command.controlId());
    StopResult result =
        lockingTransactions.execute(
            status -> {
              UUID rootThreadId =
                  runtime
                      .findRootThreadId(command.threadId())
                      .orElseThrow(HarnessVisibility::notFound);
              turnAuthorization.lockActiveForStop(actor.userId(), rootThreadId, target);
              return runtime.stopTurn(command);
            });
    ThreadSnapshot postStop = readCurrent(actor, result.thread().id());
    var dto = HarnessRuntimeResponseMapper.toStopResultDto(result, postStop, lookup(postStop));
    withAgentEnvironment(dto.getThread());
    return dto;
  }

  private <T> T withTurnLock(
      StudioPrincipal actor, Long threadId, TurnIdentity target, Supplier<T> action) {
    return lockingTransactions.execute(
        status -> {
          turnAuthorization.lockActive(actor.userId(), threadId, target);
          return action.get();
        });
  }

  private <T> T withVisibleThread(StudioPrincipal actor, Long threadId, Supplier<T> action) {
    return reads.execute(
        status -> {
          visibility.requireThread(actor, threadId);
          return action.get();
        });
  }

  private record SnapshotWithLocal(
      ThreadSnapshot snapshot, HarnessLocalRuntimeCapabilitiesDTO local) {}

  private HarnessThreadSnapshotDTO snapshotResponse(ThreadSnapshot snapshot) {
    Map<Long, HarnessUsageCostDTO> usageCosts =
        usageCostProjectionService.project(snapshot.entrySlice(), snapshot.entryState());
    HarnessThreadSnapshotDTO dto =
        HarnessRuntimeResponseMapper.toSnapshotDto(snapshot, usageCosts, lookup(snapshot));
    withAgentEnvironment(dto.getThread());
    environmentWaitProjectionService.project(List.of(dto));
    return dto;
  }

  private HarnessResponseCatalog.Lookup lookup(ThreadSnapshot snapshot) {
    return responseCatalog.lookup(
        List.of(snapshot.entryState().baseSettings()),
        snapshot.entrySlice().entries(),
        childThreadIds(List.of(snapshot)));
  }

  private static List<Long> childThreadIds(List<ThreadSnapshot> snapshots) {
    return snapshots.stream()
        .flatMap(snapshot -> snapshot.jobs().stream())
        .map(JobView::childThreadId)
        .filter(Objects::nonNull)
        .distinct()
        .toList();
  }

  private HarnessThreadDTO withAgentEnvironment(HarnessThreadDTO dto) {
    Long id = DecimalLongs.parsePositive(dto.getThreadId(), "threadId");
    applyAgentEnvironment(dto, treeActorQuery.agentEnvironmentNames(List.of(id)).get(id));
    return dto;
  }

  private static void applyAgentEnvironment(HarnessThreadDTO dto, @Nullable String name) {
    dto.getBranchSettings().setAgentEnvironmentName(name);
  }
}
