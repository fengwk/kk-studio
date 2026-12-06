package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.SetThreadYoloCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalRuntimeCapabilitiesDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessManualCompactionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUsageCostDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalRuntimeCapabilityProjection;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;
import fun.fengwk.kkstudio.platform.harness.thread.query.EnvironmentWaitProjectionService;
import fun.fengwk.kkstudio.platform.harness.thread.query.UsageCostProjectionService;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.HarnessVisibility;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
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
  private final LocalRuntimeCapabilityProjection localCapabilities;
  private final TransactionTemplate reads;
  private final TransactionTemplate lockingTransactions;

  public HarnessThreadService(
      HarnessRuntime runtime,
      UsageCostProjectionService usageCostProjectionService,
      EnvironmentWaitProjectionService environmentWaitProjectionService,
      HarnessThreadTreeActorQuery treeActorQuery,
      HarnessVisibility visibility,
      HarnessTurnAuthorization turnAuthorization,
      LocalRuntimeCapabilityProjection localCapabilities,
      PlatformTransactionManager transactionManager) {
    this.runtime = runtime;
    this.usageCostProjectionService = usageCostProjectionService;
    this.environmentWaitProjectionService = environmentWaitProjectionService;
    this.treeActorQuery = treeActorQuery;
    this.visibility = visibility;
    this.turnAuthorization = turnAuthorization;
    this.localCapabilities = localCapabilities;
    this.reads = new TransactionTemplate(transactionManager);
    reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    reads.setReadOnly(true);
    this.lockingTransactions = new TransactionTemplate(transactionManager);
    lockingTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** Validate a public Thread resource before registering its event subscription. */
  public void requireExistingThread(UUID threadId) {
    runtime
        .findThreadVersion(threadId)
        .orElseThrow(() -> new IllegalArgumentException("unknown thread: " + threadId));
  }

  /** 读取一致快照；{@code afterEntryId} 为空时返回完整历史，否则返回该游标之后的增量。 */
  public HarnessThreadSnapshotDTO getSnapshot(
      StudioPrincipal actor, UUID threadId, UUID afterEntryId) {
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

  private ThreadSnapshot readSnapshot(StudioPrincipal actor, UUID threadId, UUID afterEntryId) {
    return withVisibleThread(
        actor,
        threadId,
        () ->
            afterEntryId == null
                ? runtime.getThreadSnapshot(threadId)
                : runtime.getThreadSnapshot(threadId, afterEntryId));
  }

  public List<HarnessThreadTreeNodeDTO> getTree(StudioPrincipal actor, UUID threadId) {
    return reads.execute(
        status -> {
          visibility.requireThread(actor, threadId);
          var nodes = PublicExecutionTreeQuery.get(runtime, threadId);
          var threadIds = nodes.stream().map(node -> node.thread().id()).toList();
          return HarnessRuntimeResponseMapper.toThreadTreeDtos(
              nodes, treeActorQuery.currentActors(threadIds));
        });
  }

  public HarnessManualCompactionDTO getCompactionAvailability(
      StudioPrincipal actor, UUID threadId) {
    return HarnessRuntimeResponseMapper.toManualCompactionDto(
        withVisibleThread(actor, threadId, () -> runtime.manualCompactionAvailability(threadId)));
  }

  /**
   * 同一读取事务内按输入顺序投影多份快照；结果与游标列表等长，每份仅 Entry 切片不同。
   *
   * <p>游标列表必须非 null，但允许其中元素为 null：null 返回完整历史，祖先游标返回其后增量，head 游标返回空增量，未知或非祖先游标回退为完整历史。空列表返回空列表。
   * 费用与环境等待投影在读取事务外执行，不构成该事务快照一致性的一部分。
   */
  public List<HarnessThreadSnapshotDTO> getSnapshots(UUID threadId, List<UUID> afterEntryIds) {
    List<SnapshotWithLocal> snapshots =
        lockingTransactions.execute(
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
    Map<UUID, Entry> entries = new LinkedHashMap<>();
    for (var captured : snapshots) {
      for (var entry : captured.snapshot().entrySlice().entries()) {
        entries.putIfAbsent(entry.id(), entry);
      }
    }
    Map<UUID, HarnessUsageCostDTO> usageCosts =
        usageCostProjectionService.project(new ArrayList<>(entries.values()));
    List<HarnessThreadSnapshotDTO> responses = new ArrayList<>(snapshots.size());
    for (var captured : snapshots) {
      var dto = HarnessRuntimeResponseMapper.toSnapshotDto(captured.snapshot(), usageCosts);
      dto.setLocalRuntimeCapabilities(captured.local());
      responses.add(dto);
    }
    environmentWaitProjectionService.project(responses);
    return List.copyOf(responses);
  }

  /** 显式放弃一个执行代次；与读取快照使用相同的投影语义。 */
  public HarnessThreadSnapshotDTO abandonExecution(
      StudioPrincipal actor, UUID threadId, UUID executionId, long expectedVersion) {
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
      StudioPrincipal actor, CompactThreadCommand command) {
    CompactThreadResult result =
        writeOnRoot(actor, command.threadId(), () -> runtime.compactThread(command));
    return HarnessRuntimeResponseMapper.toCompactResultDto(
        result, readSnapshot(actor, result.thread().id(), null));
  }

  /** 更新 YOLO policy 并回读权威当前 Thread。 */
  public HarnessThreadDTO updateYolo(
      StudioPrincipal actor, SetThreadYoloCommand command, UUID turnId) {
    TurnIdentity target = turnIdentity(command.threadId(), turnId);
    ThreadState updated =
        withTurnLock(
            actor,
            command.threadId(),
            target,
            () ->
                runtime.setTurnYolo(command.threadId(), turnId, actor.userId(), command.enabled()));
    return HarnessRuntimeResponseMapper.toThreadDto(readSnapshot(actor, updated.id(), null));
  }

  /** 停止目标 Thread 与完整后代，并回读 Stop 后的权威快照。 */
  public HarnessThreadStopResultDTO stop(StudioPrincipal actor, TurnStopCommand command) {
    TurnIdentity target = turnIdentity(command.threadId(), command.turnId());
    StopResult result =
        withTurnLock(actor, command.threadId(), target, () -> runtime.stopTurn(command));
    return HarnessRuntimeResponseMapper.toStopResultDto(
        result, readSnapshot(actor, result.thread().id(), null));
  }

  private TurnIdentity turnIdentity(UUID threadId, UUID turnId) {
    TurnIdentity active =
        runtime
            .findActiveTurn(threadId)
            .filter(identity -> identity.turnId().equals(turnId))
            .orElse(null);
    if (active != null) {
      return active;
    }
    return runtime.getThreadHistory(threadId).path().entries().stream()
        .filter(entry -> entry.payload() instanceof TurnStartPayload)
        .map(entry -> (TurnStartPayload) entry.payload())
        .filter(start -> start.ownerThreadId().equals(threadId))
        .map(TurnStartPayload::identity)
        .filter(Objects::nonNull)
        .filter(identity -> identity.turnId().equals(turnId))
        .findFirst()
        .orElseThrow(
            () ->
                DomainException.conflict(
                    "TURN_TARGET_INACTIVE", "turn is not active or available for replay"));
  }

  private <T> T withTurnLock(
      StudioPrincipal actor, UUID threadId, TurnIdentity target, Supplier<T> action) {
    return lockingTransactions.execute(
        status -> {
          turnAuthorization.lockActive(actor.userId(), threadId, target);
          return action.get();
        });
  }

  // Commit the admitted write before calling the Runtime's independent snapshot transaction.
  private <T> T writeOnRoot(StudioPrincipal actor, UUID threadId, Supplier<T> write) {
    return withVisibleThread(
        actor,
        threadId,
        () -> {
          ManualThreadControlGuard.requireExecutionRoot(runtime, threadId);
          return write.get();
        });
  }

  // Runtime's live snapshot and compaction advisory still take row locks under READ COMMITTED.
  private <T> T withVisibleThread(StudioPrincipal actor, UUID threadId, Supplier<T> action) {
    return lockingTransactions.execute(
        status -> {
          visibility.lockThread(actor, threadId);
          return action.get();
        });
  }

  private record SnapshotWithLocal(
      ThreadSnapshot snapshot, HarnessLocalRuntimeCapabilitiesDTO local) {}

  private HarnessThreadSnapshotDTO snapshotResponse(ThreadSnapshot snapshot) {
    Map<UUID, HarnessUsageCostDTO> usageCosts =
        usageCostProjectionService.project(snapshot.entrySlice().entries());
    HarnessThreadSnapshotDTO dto = HarnessRuntimeResponseMapper.toSnapshotDto(snapshot, usageCosts);
    environmentWaitProjectionService.project(List.of(dto));
    return dto;
  }
}
