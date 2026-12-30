package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.spi.store.DriverThreadDeletion;
import fun.fengwk.kkstudio.harness.spi.store.ThreadStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Thread 聚合原语：Thread 行携带当前 projection，更新必须已锁定且通过 {@link ThreadState#validateTransition}。
 *
 * <p>树锁必须先于业务行锁，并按执行根 id 升序获取。{@link #delete(List)} 是应用侧深删除原语：先在已锁定的树内按锁阶梯补锁 Command、 driver 行、Tool
 * 与 Work，再移除引用这些 Thread 的全部子事实。
 */
final class InMemoryThreadStore implements ThreadStore {

  private final InMemoryHarnessTransaction tx;
  private final InMemoryState state;

  InMemoryThreadStore(InMemoryHarnessTransaction tx) {
    this.tx = tx;
    this.state = tx.state();
  }

  @Override
  public void insert(ThreadState thread) {
    tx.checkOpen();
    Objects.requireNonNull(thread, "thread");
    MillisecondTime.requireMillisecondPrecision(thread.createdAt());
    MillisecondTime.requireMillisecondPrecision(thread.updatedAt());
    InMemoryHarnessTransaction.requireAbsent(state.threads, thread.id(), "thread");
    tx.requireExistingEntry(thread.headEntryId());
    requireThreadHeadInSession(thread);
    if (thread.parentThreadId() != null && !state.threads.containsKey(thread.parentThreadId())) {
      throw new IllegalArgumentException(
          "parent thread " + thread.parentThreadId() + " does not exist");
    }
    requireUniqueRootThreadName(thread);
    InMemoryHarnessLocks locks = tx.locks();
    boolean joinedChild =
        thread.parentThreadId() != null
            && locks.hasLockedTrees()
            && locks.isLocked(InMemoryHarnessLocks.LockKey.thread(thread.parentThreadId()));
    if (!joinedChild) {
      locks.requireCanLockThread(thread.id());
    }
    state.threads.put(thread.id(), thread);
    if (joinedChild) {
      locks.recordJoinedChildThreadLock(thread.id());
    } else {
      locks.recordThreadLock(thread.id());
    }
  }

  /** Thread 的 head Entry 必须属于 Thread 持久化的 Session（Session -&gt; head 同一 Session 约束）。 */
  private void requireThreadHeadInSession(ThreadState thread) {
    if (!state.sessions.containsKey(thread.sessionId())) {
      throw new IllegalArgumentException("session " + thread.sessionId() + " does not exist");
    }
    Entry head = state.entries.get(thread.headEntryId());
    if (head == null || !head.sessionId().equals(thread.sessionId())) {
      throw new IllegalArgumentException(
          "thread head entry "
              + thread.headEntryId()
              + " must belong to thread session "
              + thread.sessionId());
    }
  }

  @Override
  public Optional<ThreadState> find(Long id) {
    tx.checkOpen();
    return Optional.ofNullable(state.threads.get(id));
  }

  @Override
  public Optional<ThreadState> lock(Long id) {
    tx.checkOpen();
    InMemoryHarnessLocks locks = tx.locks();
    locks.requireCanLockThread(id);
    ThreadState thread = state.threads.get(id);
    if (thread != null) {
      locks.recordThreadLock(id);
    }
    return Optional.ofNullable(thread);
  }

  @Override
  public List<ThreadState> listBySession(Long sessionId) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    if (!state.sessions.containsKey(sessionId)) {
      throw new IllegalArgumentException("session " + sessionId + " does not exist");
    }
    return state.threads.values().stream()
        .filter(thread -> thread.sessionId().equals(sessionId))
        .sorted(Comparator.comparing(ThreadState::createdAt).thenComparing(ThreadState::id))
        .toList();
  }

  @Override
  public List<ThreadState> listUserBySession(Long sessionId) {
    return listBySession(sessionId).stream()
        .filter(thread -> thread.kind() == ThreadKind.USER)
        .toList();
  }

  @Override
  public List<ThreadState> listChildren(Long parentThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(parentThreadId, "parentThreadId");
    return state.threads.values().stream()
        .filter(thread -> parentThreadId.equals(thread.parentThreadId()))
        .sorted(Comparator.comparing(ThreadState::id))
        .toList();
  }

  @Override
  public void renameBranch(Long threadId, String name) {
    tx.checkOpen();
    tx.locks().requireLocked(InMemoryHarnessLocks.LockKey.thread(threadId));
    var stored = find(threadId).orElseThrow();
    tx.locks().requireLocked(InMemoryHarnessLocks.LockKey.session(stored.sessionId()));
    var next = stored.renameBranch(name, tx.now());
    requireUniqueRootThreadName(next);
    state.threads.put(threadId, next);
  }

  @Override
  public void update(ThreadState thread) {
    tx.checkOpen();
    Objects.requireNonNull(thread, "thread");
    MillisecondTime.requireMillisecondPrecision(thread.createdAt());
    MillisecondTime.requireMillisecondPrecision(thread.updatedAt());
    tx.locks().requireLocked(InMemoryHarnessLocks.LockKey.thread(thread.id()));
    ThreadState stored = state.threads.get(thread.id());
    if (stored == null) {
      throw new IllegalArgumentException("thread " + thread.id() + " does not exist");
    }
    ThreadState.validateTransition(stored, thread);
    tx.requireExistingEntry(thread.headEntryId());
    requireThreadHeadInSession(thread);
    state.threads.put(thread.id(), thread);
  }

  /**
   * 模拟 {@code uk_harness_thread_root_name}：同一 Session 内执行根（parent 为 null）名称唯一，子代理与跨 Session 同名不受影响。
   * 按规范化后的原值精确比较，不引入大小写/兼容折叠。
   */
  private void requireUniqueRootThreadName(ThreadState thread) {
    if (thread.parentThreadId() != null) {
      return;
    }
    boolean conflict =
        state.threads.values().stream()
            .anyMatch(
                existing ->
                    !existing.id().equals(thread.id())
                        && existing.parentThreadId() == null
                        && existing.sessionId().equals(thread.sessionId())
                        && existing.name().equals(thread.name()));
    if (conflict) {
      throw DomainException.conflict(
          HarnessConflictReason.THREAD_NAME_CONFLICT.name(),
          "thread name "
              + thread.name()
              + " is already used by an execution root in session "
              + thread.sessionId());
    }
  }

  @Override
  public List<Long> findAncestorChain(Long threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    if (!state.threads.containsKey(threadId)) {
      return List.of();
    }
    List<Long> chain = new ArrayList<>();
    for (Long current = threadId; current != null; ) {
      chain.add(current);
      current = state.threads.get(current).parentThreadId();
    }
    return List.copyOf(chain);
  }

  @Override
  public List<ThreadState> listByRoot(Long rootThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    return state.threads.values().stream()
        .filter(thread -> thread.rootThreadId().equals(rootThreadId))
        .toList();
  }

  @Override
  public void lockTree(Long rootThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    tx.locks().lockTree(rootThreadId);
  }

  @Override
  public void prepareBranchDeletion(ThreadState root) {
    tx.checkOpen();
    tx.locks().requireLocked(InMemoryHarnessLocks.LockKey.thread(root.id()));
  }

  @Override
  public int delete(List<Long> threadIds, DriverThreadDeletion driverDeletion) {
    tx.checkOpen();
    Objects.requireNonNull(threadIds, "threadIds");
    InMemoryHarnessLocks locks = tx.locks();
    List<Long> copied = List.copyOf(threadIds).stream().sorted().toList();
    for (int i = 1; i < copied.size(); i++) {
      if (copied.get(i).equals(copied.get(i - 1))) {
        throw new IllegalArgumentException(
            "duplicate thread id " + copied.get(i) + " must not be deleted twice");
      }
    }
    for (Long threadId : copied) {
      locks.requireLocked(InMemoryHarnessLocks.LockKey.thread(threadId));
      if (!locks.isInLockedTree(threadId)) {
        throw new IllegalStateException("thread " + threadId + " is not in a locked tree");
      }
      if (!state.threads.containsKey(threadId)) {
        throw new IllegalArgumentException("thread " + threadId + " does not exist");
      }
    }
    Set<Long> threadIdSet = Set.copyOf(copied);
    for (ThreadJoin join : state.joins.values()) {
      if (threadIdSet.contains(join.childThreadId())
          || threadIdSet.contains(join.parentThreadId())) {
        throw new IllegalArgumentException(
            "cannot delete thread referenced by join " + join.invocationId());
      }
    }
    for (Long threadId : copied) {
      for (ThreadState thread : state.threads.values()) {
        if (threadId.equals(thread.parentThreadId()) && !threadIdSet.contains(thread.id())) {
          throw new IllegalArgumentException(
              "cannot delete parent thread "
                  + threadId
                  + " while child thread "
                  + thread.id()
                  + " still exists");
        }
      }
    }

    List<ThreadCommand> commands =
        state.commands.values().stream()
            .filter(command -> threadIdSet.contains(command.threadId()))
            .sorted(InMemoryHarnessLocks.COMMAND_LOCK_ORDER)
            .toList();
    for (ThreadCommand command : commands) {
      locks.lock(InMemoryHarnessLocks.LockKey.command(command.threadId(), command.sequence()));
    }

    Objects.requireNonNull(driverDeletion, "driverDeletion");
    List<WorkTarget> driverTargets = driverDeletion.lockForDeletion(tx, copied);
    Set<Long> driverTargetIds =
        driverTargets.stream().map(WorkTarget::id).collect(Collectors.toUnmodifiableSet());

    List<ToolInvocation> tools =
        state.toolInvocations.values().stream()
            .filter(tool -> threadIdSet.contains(tool.threadId()))
            .sorted(InMemoryHarnessLocks.TOOL_LOCK_ORDER)
            .toList();
    Set<Long> toolIds = new HashSet<>();
    for (ToolInvocation tool : tools) {
      toolIds.add(tool.id());
      locks.lockTool(tool);
    }

    Set<Long> jobIds = new HashSet<>();
    var jobs =
        state.shellJobs.values().stream()
            .filter(job -> threadIdSet.contains(job.threadId()))
            .sorted(Comparator.comparing(job -> job.id()))
            .toList();
    for (var job : jobs) {
      locks.lock(InMemoryHarnessLocks.LockKey.shellJob(job.id()));
      if (!job.status().terminal()) {
        throw new IllegalStateException(
            "cannot delete thread while unfinished shell job " + job.id() + " still exists");
      }
      jobIds.add(job.id());
    }

    List<WorkTarget> workTargets =
        state.works.keySet().stream()
            .filter(
                target ->
                    ((WorkTargetType.THREAD.equals(target.type())
                                || WorkTargetType.JOB_WAIT.equals(target.type()))
                            && threadIdSet.contains(target.id()))
                        || (WorkTargetType.JOB.equals(target.type())
                            && jobIds.contains(target.id()))
                        || driverTargetIds.contains(target.id())
                        || (WorkTargetType.TOOL.equals(target.type())
                            && toolIds.contains(target.id())))
            .sorted(InMemoryHarnessLocks.WORK_LOCK_ORDER)
            .toList();
    for (WorkTarget target : workTargets) {
      locks.recordWorkLock(target);
      if (WorkTargetType.JOB.equals(target.type())) {
        throw new IllegalStateException(
            "cannot delete thread while active JOB work " + target.id() + " still exists");
      }
    }

    for (WorkTarget target : workTargets) {
      state.works.remove(target);
    }
    for (ThreadCommand command : commands) {
      state.commands.remove(new InMemoryState.CommandKey(command.threadId(), command.sequence()));
    }
    for (ToolInvocation tool : tools) {
      state.toolInvocations.remove(tool.id());
    }
    driverDeletion.deleteLocked(tx, copied, driverTargets);
    for (Long threadId : copied) {
      state.threads.remove(threadId);
    }
    jobIds.forEach(state.shellJobs::remove);
    threadIdSet.forEach(state.jobWaits::remove);
    state.stopReceipts.keySet().removeIf(key -> threadIdSet.contains(key.threadId()));
    state.executions.values().removeIf(fact -> copied.contains(fact.threadId()));
    return copied.size();
  }
}
