package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.runtime.StopNodeConverger.ThreadStopContext;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.driver.TurnDrivers;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadTreeLocks;
import fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * 特性本地的同步 Stop transaction。
 *
 * <p>这并非 Store use-case 方法，也不是通用 workflow。它承担 Stop 所需的唯一一次原子分支收尾：按被停止 Turn 的 ownerThreadId 做
 * Session 级精确 replay、Command 取消、Model/Tool 收敛、Entry append、Thread version 一次递增、子 Join 结算与父
 * 通知交付，以及最终的 Work fencing。
 *
 * <p>Stop 把目标 Thread 与完整父子后代一次性置为 {@link ThreadExecutionControl#STOPPED}，为每个受影响节点持久保存 {@link
 * StoppedThreadReceipt}。已持久保存的 stopRequestId 重放直接返回整批回执，不以当前树重算、不停止之后启动的新工作。被取消的人类输入写入回执；
 * 已排队的系统通知物化为历史并同步推进输入水位。
 *
 * <p>本类只编排锁序、canonical 阶段与 Join 结算：单节点收敛在 {@link StopNodeConverger}，Turn / 通知写入在 {@link
 * StopTurnWrites}，回执组装在 {@link StopReceipts}。
 */
final class StopControl {

  private static final Comparator<WorkTarget> WORK_TARGET_ORDER =
      Comparator.comparingInt((WorkTarget target) -> target.type().rank())
          .thenComparing(target -> target.type().value())
          .thenComparing(WorkTarget::id, UuidOrder.COMPARATOR);

  private final HarnessStore store;
  private final DriverRegistry driverRegistry;
  private final StopNodeConverger nodeConverger;
  private final Consumer<UUID> shellCanceller;

  StopControl(HarnessStore store, DriverRegistry driverRegistry, Consumer<UUID> shellCanceller) {
    this.shellCanceller = Objects.requireNonNull(shellCanceller);
    this.store = Objects.requireNonNull(store, "store");
    this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry");
    this.nodeConverger = new StopNodeConverger(driverRegistry);
  }

  Commit stop(TurnStopCommand command, Consumer<Commit> afterCommit) {
    Objects.requireNonNull(command, "command");
    return stop(
        new StopCommand(command.threadId(), command.stopRequestId(), command.expectedVersion()),
        command.actorId(),
        command.turnId(),
        afterCommit);
  }

  private void cancelJoinJob(
      HarnessStore.Transaction tx,
      UUID parentThreadId,
      UUID jobId,
      UUID actorId,
      UUID turnId,
      Consumer<Commit> afterCommit) {
    var join =
        tx.joins()
            .find(jobId)
            .filter(
                j ->
                    parentThreadId.equals(j.parentThreadId())
                        && j.delivery() == JoinDelivery.NOTIFY_PARENT)
            .orElseThrow(() -> DomainException.notFound("job", "Job not found"));
    var source =
        tx.commands().find(join.childThreadId(), join.sourceCommandSequence()).orElseThrow();
    var sourceIdentity = CommandTurns.identity(tx, source);
    if (sourceIdentity == null || !actorId.equals(sourceIdentity.actorId())) {
      throw DomainException.notFound("job", "Job not found");
    }
    var child = tx.threads().find(join.childThreadId()).orElseThrow();
    if (join.matched() || child.executionControl().isStopped()) {
      return;
    }
    var parent = tx.threads().find(parentThreadId).orElseThrow();
    TurnAdmission.requireActor(tx, parent, turnId, actorId, driverRegistry);
    stopChild(tx, child, JobCancelReason.USER, afterCommit);
  }

  /** 停止一个仍可运行的子任务及其后代；调用方已持有执行树锁。 */
  private void stopChild(
      HarnessStore.Transaction tx,
      ThreadState child,
      JobCancelReason cancelReason,
      Consumer<Commit> afterCommit) {
    UUID stopId = tx.nextId();
    var tree = StopTreeCollector.collect(tx, child, stopId);
    var locked = lockSessionsAndThreads(tx, tree);
    var target = locked.get(child.id());
    var command = new StopCommand(child.id(), stopId, target.version());
    var contexts = lockStopRows(tx, requireUnusedStopIdentities(tx, tree, locked));
    var commit = converge(tx, command, target, contexts, TurnEndReason.USER_STOP, cancelReason);
    store.afterCommit(() -> afterCommit.accept(commit));
  }

  String cancelOwnJob(UUID threadId, UUID jobId, Consumer<Commit> afterCommit) {
    return store.transaction(
        tx -> {
          ThreadTreeLocks.lockForThread(tx, threadId);
          var join =
              tx.joins()
                  .find(jobId)
                  .filter(
                      j ->
                          threadId.equals(j.parentThreadId())
                              && j.delivery() == JoinDelivery.NOTIFY_PARENT)
                  .orElse(null);
          if (join != null) {
            if (join.matched()) {
              return "Already finished.";
            }
            var child = tx.threads().find(join.childThreadId()).orElseThrow();
            if (!child.executionControl().isStopped()) {
              stopChild(tx, child, JobCancelReason.MODEL, afterCommit);
            }
            return "Cancellation requested.";
          }
          var shell =
              tx.shellJobs()
                  .find(jobId)
                  .filter(job -> threadId.equals(job.threadId()))
                  .orElse(null);
          if (shell != null) {
            if (shell.status().terminal()) {
              return "Already finished.";
            }
            tx.threads().lock(threadId).orElseThrow();
            ShellJobs.requestCancel(tx, jobId, JobCancelReason.MODEL);
            store.afterCommit(() -> shellCanceller.accept(jobId));
            return "Cancellation requested.";
          }
          // 子任务与后台 shell 的回执命令都以 Job ID 作为幂等键，任务行删除后仍可辨认。
          return tx.commands().findByIdempotencyKey(threadId, jobId).isPresent()
              ? "Already finished."
              : "Not found.";
        });
  }

  void cancelJob(
      UUID threadId, String jobId, UUID actorId, UUID turnId, Consumer<Commit> afterCommit) {
    store.transaction(
        tx -> {
          ThreadTreeLocks.lockForThread(tx, threadId);
          UUID invocation = null;
          try {
            invocation = UUID.fromString(jobId);
          } catch (IllegalArgumentException nativeId) {
            /* Native IDs are opaque. */
          }
          if (invocation != null && tx.joins().find(invocation).isPresent()) {
            cancelJoinJob(tx, threadId, invocation, actorId, turnId, afterCommit);
          } else {
            var thread =
                tx.threads()
                    .lock(threadId)
                    .orElseThrow(() -> DomainException.notFound("job", "Job not found"));
            boolean pending =
                invocation != null
                    && tx.shellJobs()
                        .find(invocation)
                        .filter(job -> job.cancelReason() == null && !job.status().terminal())
                        .isPresent();
            if (invocation != null
                && ShellJobCancellation.cancel(
                    tx, thread, invocation, actorId, turnId, driverRegistry)) {
              UUID cancelled = invocation;
              if (pending) {
                store.afterCommit(() -> shellCanceller.accept(cancelled));
              }
            } else {
              cancelNativeJob(tx, threadId, jobId, actorId, turnId);
            }
          }
          return null;
        });
  }

  private void cancelNativeJob(
      HarnessStore.Transaction tx, UUID threadId, String jobId, UUID actorId, UUID turnId) {
    var thread =
        tx.threads()
            .lock(threadId)
            .orElseThrow(() -> DomainException.notFound("job", "Job not found"));
    var driver =
        TurnDrivers.driver(
            tx.entries().loadCurrent(thread.headEntryId()), thread.id(), driverRegistry);
    if (driver == null
        || driver.liveExecution(DriverCommits.storageOf(tx, driver.id()), thread).isEmpty()) {
      throw DomainException.notFound("job", "Job not found");
    }
    TurnAdmission.requireActor(tx, thread, turnId, actorId, driverRegistry);
    var request = driver.cancelJob(thread, jobId, DriverCommits.of(tx, driver.id()));
    if (request == null) {
      throw DomainException.notFound("job", "Job not found");
    }
    tx.work().request(request.target(), request.requiredEnvironmentId());
  }

  void stopRoot(UUID rootThreadId, Consumer<Commit> afterCommit) {
    store.transaction(
        tx -> {
          tx.threads().lockTree(rootThreadId);
          var root = tx.threads().find(rootThreadId);
          if (root.isEmpty()) {
            return null;
          }
          if (!rootThreadId.equals(root.get().rootThreadId())) {
            throw new IllegalArgumentException("stop target must be an execution root");
          }
          UUID stopRequestId = tx.nextId();
          var tree = StopTreeCollector.collect(tx, root.get(), stopRequestId);
          var lockedThreads = lockSessionsAndThreads(tx, tree);
          var command =
              new StopCommand(
                  rootThreadId, stopRequestId, lockedThreads.get(rootThreadId).version());
          var commit = stopLocked(tx, command, null, null, tree, lockedThreads);
          store.afterCommit(() -> afterCommit.accept(commit));
          return null;
        });
  }

  private record RevokedSubtree(StopCommand command) {}

  void stopRevokedTurns(
      Collection<UUID> rootIds,
      Predicate<TurnIdentity> revoked,
      BiPredicate<TurnIdentity, ExecutionExitFact> revokedExecution,
      Consumer<Commit> afterCommit) {
    store.transaction(
        tx -> {
          List<StopTreeCollector.Tree> roots = new ArrayList<>();
          for (UUID rootId : rootIds.stream().distinct().sorted(UuidOrder.COMPARATOR).toList()) {
            tx.threads().lockTree(rootId);
            tx.threads()
                .find(rootId)
                .ifPresent(
                    root -> {
                      if (!rootId.equals(root.rootThreadId())) {
                        throw new IllegalArgumentException(
                            "revocation target must be an execution root");
                      }
                      var command = new StopCommand(rootId, tx.nextId(), root.version());
                      roots.add(StopTreeCollector.collect(tx, command));
                    });
          }
          // Acquire each rank across the whole batch. Sequential stopTurn calls would try to
          // take the second tree's row locks after locking Work for the first tree.
          for (UUID sessionId :
              roots.stream()
                  .flatMap(root -> root.sessionIds().stream())
                  .distinct()
                  .sorted(UuidOrder.COMPARATOR)
                  .toList()) {
            tx.sessions().lockForKeyShare(sessionId).orElseThrow();
          }
          Map<UUID, ThreadState> locked = new HashMap<>();
          for (UUID threadId :
              roots.stream()
                  .flatMap(root -> root.threadIds().stream())
                  .distinct()
                  .sorted(UuidOrder.COMPARATOR)
                  .toList()) {
            locked.put(threadId, tx.threads().lock(threadId).orElseThrow());
          }
          List<RevokedSubtree> subtrees = new ArrayList<>();
          List<StopTreeCollector.Candidate> candidates = new ArrayList<>();
          Map<UUID, UUID> subtreeByThread = new HashMap<>();
          for (var root : roots) {
            // Parent-first discovery ensures that overlapping matches converge only once.
            for (var candidate : root.candidates()) {
              ThreadState thread = locked.get(candidate.thread().id());
              if (!subtreeByThread.containsKey(thread.id())) {
                TurnIdentity identity =
                    TurnAdmission.currentForRevocation(tx, thread, driverRegistry);
                // 仅残留退出时按账本撤权，不改写已经关闭的历史；用户显式 Stop 仍可处理 EXIT_PENDING。
                var activity = ExecutionActivity.read(tx, thread, driverRegistry);
                if (identity != null
                    && !activity.converged()
                    && activity.status() != ThreadRuntimeStatus.EXIT_PENDING
                    && revoked.test(identity)) {
                  var command = new StopCommand(thread.id(), tx.nextId(), thread.version());
                  var subtree = StopTreeCollector.collect(tx, command);
                  var members = requireUnusedStopIdentities(tx, subtree, locked);
                  for (var member : members) {
                    subtreeByThread.put(member.thread().id(), thread.id());
                  }
                  subtrees.add(new RevokedSubtree(command));
                  candidates.addAll(members);
                }
              }
              // The current head is not evidence of which turn owns a surviving generation.
              // Mark ledger-bound generations independently, even if their Thread is already idle
              // or was stopped by a user. Never rewrite a previously closed turn.
              markRevokedExecutions(tx, thread, revoked, revokedExecution);
            }
          }
          Map<UUID, List<ThreadStopContext>> byTarget = new HashMap<>();
          for (ThreadStopContext ctx : lockStopRows(tx, candidates)) {
            byTarget
                .computeIfAbsent(subtreeByThread.get(ctx.thread().id()), id -> new ArrayList<>())
                .add(ctx);
          }
          for (var subtree : subtrees) {
            UUID target = subtree.command().threadId();
            Commit commit =
                converge(
                    tx,
                    subtree.command(),
                    locked.get(target),
                    byTarget.get(target),
                    TurnEndReason.ACCESS_REVOKED,
                    JobCancelReason.ACCESS_REVOKED);
            store.afterCommit(() -> afterCommit.accept(commit));
          }
          return null;
        });
  }

  private static void markRevokedExecutions(
      HarnessStore.Transaction tx,
      ThreadState thread,
      Predicate<TurnIdentity> revoked,
      BiPredicate<TurnIdentity, ExecutionExitFact> revokedExecution) {
    var exits =
        Stream.concat(
                tx.exits().loadUnconfirmed(thread.id()).stream(),
                tx.exits().loadAbandoned(thread.id()).stream())
            .iterator();
    while (exits.hasNext()) {
      var fact = exits.next();
      if (fact.accessRevokedAt() != null || fact.turnStartEntryId() == null) {
        continue;
      }
      var anchor = tx.entries().find(fact.turnStartEntryId()).orElseThrow();
      if (anchor.payload() instanceof TurnStartPayload start
          && start.ownerThreadId().equals(thread.id())
          && start.identity() != null
          && (revoked.test(start.identity()) || revokedExecution.test(start.identity(), fact))) {
        tx.exits().markAccessRevoked(fact, tx.now());
      }
    }
  }

  private Commit stop(
      StopCommand command, UUID actorId, UUID turnId, Consumer<Commit> afterCommit) {
    Objects.requireNonNull(command, "command");
    Objects.requireNonNull(afterCommit, "afterCommit");
    return store.transaction(
        tx -> {
          Commit commit = stop(tx, command, actorId, turnId);
          // 进程内取消绑定物理 commit：无外层事务时 Stop 事务提交后触发，加入外层事务时只在外层真正提交后触发，回滚不触发。
          store.afterCommit(() -> afterCommit.accept(commit));
          return commit;
        });
  }

  private Commit stop(HarnessStore.Transaction tx, StopCommand command, UUID actorId, UUID turnId) {
    // 树锁必须在任何业务行锁之前获取
    ThreadTreeLocks.lockForThread(tx, command.threadId());
    StopTreeCollector.Tree tree = StopTreeCollector.collect(tx, command);
    return stopLocked(tx, command, actorId, turnId, tree, lockSessionsAndThreads(tx, tree));
  }

  private Commit stopLocked(
      HarnessStore.Transaction tx,
      StopCommand command,
      UUID actorId,
      UUID turnId,
      StopTreeCollector.Tree tree,
      Map<UUID, ThreadState> lockedThreads) {
    ThreadState lockedTarget = lockedThreads.get(command.threadId());
    Optional<Commit> replayed = replayStoredStop(tx, command, lockedTarget);
    if (replayed.isPresent()) {
      if (actorId != null) {
        requireStopReplayTurn(tx, command, actorId, turnId);
      }
      return replayed.get();
    }
    if (actorId != null) {
      // 首次 Stop 必须验证目标属于当前 actor/turn；重放身份核对走持久回执与历史边界，不把身份写进 TURN_END。
      stopIdentity(tx, lockedTarget, turnId, actorId);
    }
    List<StopTreeCollector.Candidate> toStop = requireUnusedStopIdentities(tx, tree, lockedThreads);
    List<ThreadStopContext> contexts = lockStopRows(tx, toStop);
    return converge(
        tx, command, lockedTarget, contexts, TurnEndReason.USER_STOP, JobCancelReason.USER);
  }

  private TurnIdentity stopIdentity(
      HarnessStore.Transaction tx, ThreadState thread, UUID turnId, UUID actorId) {
    // STOPPED 隐藏活动身份；仍等待退出的本地运行允许携原 turnId 重放停止。
    TurnIdentity closed =
        thread.executionControl().isStopped() ? closedLocalAwaitingExit(tx, thread) : null;
    return matchesIdentity(closed, actorId, turnId)
        ? closed
        : TurnAdmission.requireActor(tx, thread, turnId, actorId, driverRegistry);
  }

  private static TurnIdentity closedLocalAwaitingExit(
      HarnessStore.Transaction tx, ThreadState thread) {
    var current = tx.entries().loadCurrent(thread.headEntryId());
    var anchor = current.referencedTurnStartEntry();
    if (anchor == null
        || !(anchor.payload() instanceof TurnStartPayload start)
        || !start.ownerThreadId().equals(thread.id())
        || start.identity() == null) {
      return null;
    }
    return tx.exits().loadUnconfirmed(thread.id()).stream()
            .anyMatch(
                fact ->
                    fact.kind() == ExecutionExitKind.LOCAL_TURN
                        && fact.turnStartEntryId() != null
                        && tx.entries()
                            .find(fact.turnStartEntryId())
                            .filter(
                                entry ->
                                    entry.payload() instanceof TurnStartPayload source
                                        && thread.id().equals(source.ownerThreadId())
                                        && start.identity().equals(source.identity()))
                            .isPresent())
        ? start.identity()
        : null;
  }

  private static void requireStopReplayTurn(
      HarnessStore.Transaction tx, StopCommand command, UUID actorId, UUID turnId) {
    for (StoppedThreadReceipt receipt :
        tx.stops().loadByRootRequest(command.threadId(), command.stopRequestId())) {
      if (!receipt.threadId().equals(command.threadId())
          || receipt.stoppedTurnEndEntryId() == null) {
        continue;
      }
      Entry boundary = tx.entries().find(receipt.stoppedTurnEndEntryId()).orElseThrow();
      if (boundary.payload() instanceof TurnEndPayload end) {
        Entry startEntry = tx.entries().find(end.turnStartEntryId()).orElseThrow();
        if (startEntry.payload() instanceof TurnStartPayload start
            && matchesIdentity(start.identity(), actorId, turnId)) {
          return;
        }
      } else if (boundary.payload() instanceof StopPayload
          && stopBoundaryMatchesIdentity(tx, command, boundary, actorId, turnId)) {
        return;
      }
    }
    throw conflict(
        HarnessConflictReason.TURN_TARGET_INACTIVE,
        "stop request does not belong to this actor and turn");
  }

  /** 纯 STOP 控制边界自身不存身份：按边界位置最近的本 Thread TURN_START 或本 stopRequestId 取消的命令身份核对归属。 */
  private static boolean stopBoundaryMatchesIdentity(
      HarnessStore.Transaction tx, StopCommand command, Entry boundary, UUID actorId, UUID turnId) {
    List<Entry> entries = tx.entries().loadPath(boundary.id()).entries();
    for (int i = entries.size() - 1; i >= 0; i--) {
      if (entries.get(i).payload() instanceof TurnStartPayload start
          && command.threadId().equals(start.ownerThreadId())
          && start.identity() != null) {
        if (matchesIdentity(start.identity(), actorId, turnId)) {
          return true;
        }
        break;
      }
    }
    for (ThreadCommand cancelled :
        tx.commands().loadCancelledByRequest(command.threadId(), command.stopRequestId())) {
      if (matchesIdentity(CommandTurns.identity(tx, cancelled), actorId, turnId)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesIdentity(TurnIdentity identity, UUID actorId, UUID turnId) {
    return identity != null
        && identity.actorId().equals(actorId)
        && identity.turnId().equals(turnId);
  }

  /** 规范锁序：Sessions (KEY SHARE) → Threads (FOR UPDATE, UuidOrder)。 */
  private static Map<UUID, ThreadState> lockSessionsAndThreads(
      HarnessStore.Transaction tx, StopTreeCollector.Tree tree) {
    for (UUID sessionId : tree.sessionIds()) {
      tx.sessions().lockForKeyShare(sessionId).orElseThrow();
    }
    Map<UUID, ThreadState> lockedThreads = new HashMap<>();
    for (UUID threadId : tree.threadIds()) {
      ThreadState locked =
          tx.threads()
              .lock(threadId)
              .orElseThrow(
                  () ->
                      DomainException.notFound("thread", "thread " + threadId + " does not exist"));
      lockedThreads.put(threadId, locked);
    }
    return lockedThreads;
  }

  /**
   * durable receipt replay 先于 version CAS：按 (rootThreadId, rootStopRequestId) 返回持久保存的记录，不以当前树重算，
   * 也不停止其后启动的新工作。
   */
  private static Optional<Commit> replayStoredStop(
      HarnessStore.Transaction tx, StopCommand command, ThreadState lockedTarget) {
    List<StoppedThreadReceipt> stored =
        tx.stops().loadByRootRequest(command.threadId(), command.stopRequestId());
    if (!stored.isEmpty()) {
      return Optional.of(StopReceipts.replay(lockedTarget, stored));
    }
    // 单节点回执命中但没有该 root 对：该派生 stopRequestId 已被其它 root 使用，派生身份不得伪装成新的 root。
    if (tx.stops().findReceipt(command.threadId(), command.stopRequestId()).isPresent()) {
      throw conflict(
          HarnessConflictReason.STOP_REQUEST_ID_REUSED,
          "stopRequestId "
              + command.stopRequestId()
              + " on thread "
              + command.threadId()
              + " is already used by another stop root");
    }
    if (lockedTarget.version() != command.expectedVersion()) {
      throw conflict(
          HarnessConflictReason.STALE_VERSION,
          "thread "
              + lockedTarget.id()
              + " version "
              + lockedTarget.version()
              + " does not match expected "
              + command.expectedVersion());
    }
    return Optional.empty();
  }

  /**
   * 首次 Stop：任何节点的身份都不能已被使用——若某节点的 (threadId, stopRequestId) 已存在（来自其它 root 或非 Stop 关闭操作），
   * 必须明确冲突，绝不静默跳过部分集合。
   */
  private static List<StopTreeCollector.Candidate> requireUnusedStopIdentities(
      HarnessStore.Transaction tx,
      StopTreeCollector.Tree tree,
      Map<UUID, ThreadState> lockedThreads) {
    List<StopTreeCollector.Candidate> toStop = new ArrayList<>(tree.candidates().size());
    for (StopTreeCollector.Candidate candidate : tree.candidates()) {
      ThreadState locked = lockedThreads.get(candidate.thread().id());
      if (tx.stops().findReceipt(locked.id(), candidate.stopRequestId()).isPresent()) {
        throw conflict(
            HarnessConflictReason.STOP_REQUEST_ID_REUSED,
            "stop identity ("
                + locked.id()
                + ", "
                + candidate.stopRequestId()
                + ") is already used by another stop root");
      }
      toStop.add(new StopTreeCollector.Candidate(locked, candidate.stopRequestId()));
    }
    return toStop;
  }

  /**
   * 按规范锁序取得 Commands → Driver 私有行 → Tool siblings → Work 的锁与只读事实。
   *
   * <p>遍历中只做只读读取，terminal 结果物化与收敛统一留到全锁完成后再做；Work 锁覆盖 TerminalPending 节点仍持有的 MODEL/TOOL Work，并先锁后删。
   */
  private List<ThreadStopContext> lockStopRows(
      HarnessStore.Transaction tx, List<StopTreeCollector.Candidate> toStop) {
    Map<UUID, List<ThreadCommand>> queuedByThread = new HashMap<>();
    Map<UUID, EntryPath> pathsByThread = new HashMap<>();
    Map<UUID, EntryCurrentState> statesByThread = new HashMap<>();
    for (StopTreeCollector.Candidate candidate : toStop) {
      EntryPath path = tx.entries().loadPath(candidate.thread().headEntryId());
      pathsByThread.put(candidate.thread().id(), path);
      statesByThread.put(candidate.thread().id(), EntryCurrentState.from(path));
      queuedByThread.put(
          candidate.thread().id(), tx.commands().loadQueued(candidate.thread().id()));
    }

    Map<UUID, LockedDriverState> driverStatesByThread = new HashMap<>();
    for (StopTreeCollector.Candidate candidate : toStop) {
      EntryCurrentState state = statesByThread.get(candidate.thread().id());
      LockedDriverState lockedState =
          TurnDrivers.lockState(tx, candidate.thread(), state, driverRegistry);
      driverStatesByThread.put(candidate.thread().id(), lockedState);
    }

    List<ThreadStopContext> contexts = new ArrayList<>();
    for (StopTreeCollector.Candidate candidate : toStop) {
      EntryPath path = pathsByThread.get(candidate.thread().id());
      LockedDriverState driverState = driverStatesByThread.get(candidate.thread().id());
      List<ToolInvocation> siblings =
          StopNodeConverger.loadAssistantSiblings(tx, candidate.thread(), path, driverState);
      contexts.add(
          new ThreadStopContext(
              candidate.thread(),
              candidate.stopRequestId(),
              queuedByThread.get(candidate.thread().id()),
              driverState,
              siblings));
    }

    contexts.stream()
        .flatMap(ctx -> tx.shellJobs().loadUnfinished(ctx.thread().id()).stream())
        .sorted(Comparator.comparing(ShellJob::id, UuidOrder.COMPARATOR))
        .forEach(job -> tx.shellJobs().lockForUpdate(job.id()).orElseThrow());
    lockAndDeleteWork(tx, contexts);
    return contexts;
  }

  /** Work 锁与立即删除（覆盖 TerminalPending 节点仍持有的 MODEL/TOOL Work，先于任何物化删除）。 */
  private static void lockAndDeleteWork(
      HarnessStore.Transaction tx, List<ThreadStopContext> contexts) {
    List<WorkTarget> allWorkTargets = new ArrayList<>();
    Set<WorkTarget> retainedWorkTargets = new LinkedHashSet<>();
    for (ThreadStopContext ctx : contexts) {
      allWorkTargets.add(new WorkTarget(WorkTargetType.THREAD, ctx.thread().id()));
      for (var job : tx.shellJobs().loadUnfinished(ctx.thread().id())) {
        WorkTarget jobTarget = new WorkTarget(WorkTargetType.JOB, job.id());
        allWorkTargets.add(jobTarget);
        retainedWorkTargets.add(jobTarget);
      }
      if (ctx.driverState().workTarget() != null) {
        allWorkTargets.add(ctx.driverState().workTarget());
      }
      for (WorkTarget retained : ctx.driverState().retainedWorkTargets()) {
        allWorkTargets.add(retained);
        retainedWorkTargets.add(retained);
      }
      for (ToolInvocation sibling : ctx.toolSiblings()) {
        allWorkTargets.add(new WorkTarget(WorkTargetType.TOOL, sibling.id()));
      }
    }
    List<WorkTarget> orderedTargets =
        allWorkTargets.stream().distinct().sorted(WORK_TARGET_ORDER).toList();
    for (WorkTarget target : orderedTargets) {
      tx.work().lock(target);
    }
    for (WorkTarget target : orderedTargets) {
      if (!retainedWorkTargets.contains(target)) {
        tx.work().delete(target);
      }
    }
  }

  /** 自底向上逐节点收敛，然后结算 Join、落回执并组装提交结果。 */
  private Commit converge(
      HarnessStore.Transaction tx,
      StopCommand command,
      ThreadState lockedTarget,
      List<ThreadStopContext> contexts,
      TurnEndReason reason,
      JobCancelReason targetCancelReason) {
    Set<UUID> driverExecutionIds = new LinkedHashSet<>();
    Set<UUID> toolExecutionIds = new LinkedHashSet<>();
    List<StoppedThreadReceipt> receipts = new ArrayList<>();
    List<ThreadState> stoppedStates = new ArrayList<>();
    List<StopNodeConverger.Materialized> committedTerminals = new ArrayList<>();
    Instant now = tx.now();

    for (ThreadStopContext original : contexts.reversed()) {
      JobCancelReason nodeCancelReason =
          original.thread().id().equals(command.threadId())
              ? targetCancelReason
              : reason == TurnEndReason.ACCESS_REVOKED
                  ? JobCancelReason.ACCESS_REVOKED
                  : JobCancelReason.OWNER_STOPPED;
      StopNodeConverger.Converged node =
          nodeConverger.converge(tx, original, committedTerminals, now, reason, nodeCancelReason);
      for (var job :
          tx.shellJobs().loadUnfinished(node.thread().id()).stream()
              .sorted(Comparator.comparing(ShellJob::id, UuidOrder.COMPARATOR))
              .toList()) {
        ShellJobs.requestCancel(
            tx,
            job.id(),
            reason == TurnEndReason.ACCESS_REVOKED
                ? JobCancelReason.ACCESS_REVOKED
                : JobCancelReason.OWNER_STOPPED);
        store.afterCommit(() -> shellCanceller.accept(job.id()));
      }
      driverExecutionIds.addAll(node.driverExecutionIds());
      toolExecutionIds.addAll(node.toolExecutionIds());
      stoppedStates.add(node.thread());
      receipts.add(node.receipt());
    }

    StopReceipts.requireTargetReceipt(receipts, command.threadId());
    tx.stops().insertReceipts(command.threadId(), command.stopRequestId(), receipts);
    deliverJoins(tx, committedTerminals, stoppedStates, receipts, now);
    ThreadState target = tx.threads().find(command.threadId()).orElse(lockedTarget);
    return StopReceipts.commit(target, receipts, driverExecutionIds, toolExecutionIds);
  }

  /**
   * Join 结算与父通知：所有节点已 STOPPED；父节点若在本集合内则通知直接固化到历史，否则投递为父命令并唤醒。已提交的最终结果先结算；
   * 延迟交付到全部节点关闭之后，避免父节点接到通知后又被本次 Stop 取消。
   */
  private void deliverJoins(
      HarnessStore.Transaction tx,
      List<StopNodeConverger.Materialized> committedTerminals,
      List<ThreadState> stoppedStates,
      List<StoppedThreadReceipt> receipts,
      Instant now) {
    for (StopNodeConverger.Materialized terminal : committedTerminals) {
      ThreadLifecycleCoordinator.matchAndDeliverTerminalJoins(
          tx,
          terminal.thread(),
          terminal.terminalEntryId(),
          terminal.finalAnswerEntryId(),
          now,
          false,
          driverRegistry);
    }
    for (ThreadState stopped : stoppedStates) {
      UUID boundary = stoppedBoundary(receipts, stopped);
      if (boundary == null) {
        // 没有自有停止边界时不能冻结 Join 结果。
        continue;
      }
      ThreadLifecycleCoordinator.matchAndDeliverTerminalJoins(
          tx, stopped, boundary, null, now, true, driverRegistry);
    }
  }

  private static UUID stoppedBoundary(List<StoppedThreadReceipt> receipts, ThreadState stopped) {
    for (StoppedThreadReceipt receipt : receipts) {
      if (receipt.threadId().equals(stopped.id())) {
        return receipt.stoppedTurnEndEntryId();
      }
    }
    return null;
  }

  private static DomainException conflict(HarnessConflictReason reason, String message) {
    return DomainException.conflict(reason.name(), message);
  }

  /** Durable Stop 结果，加上 transaction 提交后需取消的全部 process-local execution。 */
  record Commit(StopResult result, List<UUID> driverExecutionIds, List<UUID> toolExecutionIds) {

    Commit {
      result = Objects.requireNonNull(result, "result");
      driverExecutionIds =
          List.copyOf(Objects.requireNonNull(driverExecutionIds, "driverExecutionIds"));
      toolExecutionIds = List.copyOf(Objects.requireNonNull(toolExecutionIds, "toolExecutionIds"));
    }
  }
}
