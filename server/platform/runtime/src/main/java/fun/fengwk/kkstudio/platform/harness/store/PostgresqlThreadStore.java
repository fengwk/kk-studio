package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.spi.store.DriverThreadDeletion;
import fun.fengwk.kkstudio.harness.spi.store.ThreadStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockRank;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Thread 聚合的 PostgreSQL 实现。 */
final class PostgresqlThreadStore implements ThreadStore {

  private final PostgresqlHarnessTransaction tx;

  PostgresqlThreadStore(PostgresqlHarnessTransaction tx) {
    this.tx = tx;
  }

  @Override
  public void insert(ThreadState thread) {
    tx.checkOpen();
    Objects.requireNonNull(thread, "thread");
    requireThreadHeadInSession(thread);
    boolean joinedChild =
        thread.parentThreadId() != null
            && tx.hasLockedTrees()
            && tx.isLocked(LockKey.thread(thread.parentThreadId()));
    boolean lockedNewRoot =
        thread.id().equals(thread.rootThreadId()) && tx.hasLockedTree(thread.id());
    if (lockedNewRoot) {
      tx.requireCanLockRank(LockRank.THREAD);
    } else if (!joinedChild) {
      tx.requireCanLockThread(thread.id());
    }
    try {
      tx.updateJdbc(
          """
          insert into harness_thread (
              id, session_id, parent_thread_id, head_entry_id, request_hash, name,
              root_thread_id, yolo_enabled_by_user_id, kind, max_output_tokens,
              execution_control, input_through_sequence,
              next_command_sequence, version, created_at, updated_at
          ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """,
          thread.id(),
          thread.sessionId(),
          thread.parentThreadId(),
          thread.headEntryId(),
          thread.creationRequestHash(),
          thread.name(),
          thread.rootThreadId(),
          thread.yoloEnabledBy(),
          thread.kind().name(),
          thread.maxOutputTokens(),
          thread.executionControl().name(),
          thread.inputThroughSequence(),
          thread.nextCommandSequence(),
          thread.version(),
          PostgresqlHarnessRows.timestamp(thread.createdAt()),
          PostgresqlHarnessRows.timestamp(thread.updatedAt()));
    } catch (IllegalArgumentException error) {
      throw tx.translateThreadNameConflict(thread, error);
    }
    // 插入即持久化了新的权威快照。
    tx.notifyThreadSnapshotChanged(thread.id());
    if (thread.parentThreadId() != null) {
      tx.notifyThreadSnapshotChanged(thread.parentThreadId());
    }
    tx.notifyExecutionTree(thread.rootThreadId());
    if (joinedChild) {
      // A newly created child has no pre-existing row to lock in ID order. Its parent is
      // already locked inside the same tree transaction; no other tree writer can race it.
      tx.recordJoinedChildThreadLock(thread.id());
    } else if (lockedNewRoot) {
      // No pre-existing row to acquire in ID order; the target tree is already fenced.
      tx.recordNewRootThreadLock(thread.id());
    } else {
      tx.recordThreadLock(thread.id());
    }
  }

  /** Thread 的 head Entry 必须属于 Thread 持久化的 Session（由同一 Session 的复合 FK 强制，这里给出更早的显式检查）。 */
  private void requireThreadHeadInSession(ThreadState thread) {
    if (tx.sessions().find(thread.sessionId()).isEmpty()) {
      throw new IllegalArgumentException("session " + thread.sessionId() + " does not exist");
    }
    Boolean sameSession =
        tx.queryForObject(
            """
            select exists (
                select 1
                from harness_entry
                where id = ? and session_id = ?
            )
            """,
            Boolean.class,
            thread.headEntryId(),
            thread.sessionId());
    if (!Boolean.TRUE.equals(sameSession)) {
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
    return tx.queryOne(
        "select * from harness_thread where id = ?", PostgresqlHarnessRows.THREAD, id);
  }

  @Override
  public List<ThreadState> findAll(Collection<Long> ids) {
    tx.checkOpen();
    List<Long> list = ids.stream().distinct().toList();
    if (list.isEmpty()) {
      return List.of();
    }
    return tx.queryList(
        "select * from harness_thread where id in ("
            + PostgresqlHarnessTransaction.placeholders(list.size())
            + ")",
        PostgresqlHarnessRows.THREAD,
        list.toArray());
  }

  @Override
  public Optional<ThreadState> lock(Long id) {
    tx.checkOpen();
    if (tx.isLocked(LockKey.thread(id))) {
      return find(id);
    }
    tx.requireCanLockThread(id);
    Optional<ThreadState> thread =
        tx.queryOne(
            "select * from harness_thread where id = ? for update",
            PostgresqlHarnessRows.THREAD,
            id);
    thread.ifPresent(ignored -> tx.recordThreadLock(id));
    return thread;
  }

  @Override
  public List<ThreadState> listBySession(Long sessionId) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    if (tx.sessions().find(sessionId).isEmpty()) {
      throw new IllegalArgumentException("session " + sessionId + " does not exist");
    }
    return tx.queryList(
        """
        select *
        from harness_thread
        where session_id = ?
        order by created_at, id
        """,
        PostgresqlHarnessRows.THREAD,
        sessionId);
  }

  @Override
  public List<ThreadState> listUserBySession(Long sessionId) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    if (tx.sessions().find(sessionId).isEmpty()) {
      throw new IllegalArgumentException("session " + sessionId + " does not exist");
    }
    return tx.queryList(
        """
        select *
        from harness_thread
        where session_id = ? and kind = 'USER'
        order by created_at, id
        """,
        PostgresqlHarnessRows.THREAD,
        sessionId);
  }

  @Override
  public List<ThreadState> listChildren(Long parentThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(parentThreadId, "parentThreadId");
    return tx.queryList(
        """
        select *
        from harness_thread
        where parent_thread_id = ?
        order by id
        """,
        PostgresqlHarnessRows.THREAD,
        parentThreadId);
  }

  @Override
  public void renameBranch(Long threadId, String name) {
    tx.checkOpen();
    tx.requireLocked(LockKey.thread(threadId));
    var stored = find(threadId).orElseThrow();
    tx.requireLocked(LockKey.session(stored.sessionId()));
    var next = stored.renameBranch(name, tx.now());
    if (next == stored) {
      return;
    }
    int updated =
        tx.updateJdbc(
            "update harness_thread set name = ?, version = ?, updated_at = ? where id = ?",
            next.name(),
            next.version(),
            PostgresqlHarnessRows.timestamp(next.updatedAt()),
            threadId);
    tx.requireSingleUpdate(updated, "thread", threadId);
    tx.notifyThreadSnapshotChanged(threadId);
    tx.notifyExecutionTree(threadId);
  }

  @Override
  public void update(ThreadState thread) {
    tx.checkOpen();
    Objects.requireNonNull(thread, "thread");
    tx.requireLocked(LockKey.thread(thread.id()));
    ThreadState stored =
        tx.threads()
            .find(thread.id())
            .orElseThrow(
                () -> new IllegalArgumentException("thread " + thread.id() + " does not exist"));
    ThreadState.validateTransition(stored, thread);
    requireThreadHeadInSession(thread);
    int updated =
        tx.updateJdbc(
            """
            update harness_thread
            set head_entry_id = ?,
                yolo_enabled_by_user_id = ?,
                execution_control = ?,
                input_through_sequence = ?,
                next_command_sequence = ?,
                version = ?,
                updated_at = ?
            where id = ?
            """,
            thread.headEntryId(),
            thread.yoloEnabledBy(),
            thread.executionControl().name(),
            thread.inputThroughSequence(),
            thread.nextCommandSequence(),
            thread.version(),
            PostgresqlHarnessRows.timestamp(thread.updatedAt()),
            thread.id());
    tx.requireSingleUpdate(updated, "thread", thread.id());
    if (stored.version() != thread.version()) {
      // 仅以写前事实（stored）与成功写后事实（thread）比较：同 version 写入（exact replay）保持静默。
      tx.notifyThreadSnapshotChanged(thread.id());
      if (thread.parentThreadId() != null) {
        tx.notifyThreadSnapshotChanged(thread.parentThreadId());
      }
      tx.notifyExecutionTree(thread.rootThreadId());
    }
  }

  @Override
  public List<Long> findAncestorChain(Long threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.queryList(
        """
        with recursive ancestors as (
            select id, parent_thread_id, 0 as depth
            from harness_thread where id = ?
            union all
            select t.id, t.parent_thread_id, ancestors.depth + 1
            from harness_thread t join ancestors on t.id = ancestors.parent_thread_id
        )
        select id from ancestors order by depth
        """,
        (rs, ignored) -> rs.getObject("id", Long.class),
        threadId);
  }

  @Override
  public List<ThreadState> listByRoot(Long rootThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    return tx.queryList(
        "select * from harness_thread where root_thread_id = ?",
        PostgresqlHarnessRows.THREAD,
        rootThreadId);
  }

  @Override
  public void lockTree(Long rootThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    tx.lockTree(rootThreadId);
  }

  @Override
  public void prepareBranchDeletion(ThreadState root) {
    tx.checkOpen();
    tx.requireLocked(LockKey.thread(root.id()));
    tx.requireLocked(LockKey.session(root.sessionId()));
    if (WorkspaceCheckpoints.isPendingThread(tx, root.id())) {
      throw DomainException.conflict(
          "WORKSPACE_CHECKPOINT_PENDING", "Workspace checkpoint is still pending");
    }
    // 对存活分支的公共祖先去重。待转移检查点同属一条链，只需找出仍包含最深共享点的一个公开根。
    tx.updateJdbc(
        """
        with recursive siblings as (
          select id, head_entry_id from harness_thread
          where session_id = ? and kind = 'USER' and id <> ?
        ), kept(id) as (
          select head_entry_id from siblings
          union
          select e.parent_entry_id from kept k join harness_entry e on e.id = k.id
          where e.parent_entry_id is not null
        ), shared as (
          select e.id, e.sequence from workspace_checkpoint c
          join harness_entry e on e.id = c.turn_end_entry_id join kept k on k.id = e.id
          where c.thread_id = ?
        ), descendants(id) as (
          (select id from shared order by sequence desc limit 1)
          union all
          select e.id from descendants d join harness_entry e on e.parent_entry_id = d.id
          where e.session_id = ?
        )
        update workspace_checkpoint c set updated_at = current_timestamp, thread_id = (
          select min(s.id) from siblings s join descendants d on d.id = s.head_entry_id
        ) where c.turn_end_entry_id in (select id from shared)
        """,
        root.sessionId(),
        root.id(),
        root.id(),
        root.sessionId());
  }

  // ---------- 应用侧深删除原语 ----------

  /**
   * 深删除一组 Thread：先按 ID 顺序锁定依赖事实，再物理删除依赖行与 Thread 行，最后按执行根发布失效。
   *
   * <p>锁阶梯与删除顺序都是协议的一部分：调用方必须已持有目标 Thread 锁与所在执行树的树锁。
   */
  @Override
  public int delete(List<Long> threadIds, DriverThreadDeletion driverDeletion) {
    tx.checkOpen();
    Objects.requireNonNull(threadIds, "threadIds");
    List<Long> targets = requireDeletableThreads(threadIds);
    if (targets.isEmpty()) {
      return 0;
    }
    lockCommands(targets);
    List<WorkTarget> driverTargets = lockDriverFacts(targets, driverDeletion);
    List<ToolInvocation> lockedTools = lockTools(targets);
    List<Long> lockedShellJobIds = lockSettledShellJobs(targets);
    List<WorkTarget> lockedWorkTargets =
        lockWorkTargets(targets, driverTargets, lockedTools, lockedShellJobIds);
    // 删除前读取受影响执行根：行一旦删除就无法再解析根身份。
    Set<Long> executionRoots = executionRoots(targets);
    deleteDependentRows(
        targets, lockedWorkTargets, lockedTools, lockedShellJobIds, driverDeletion, driverTargets);
    deleteThreadRows(targets);
    targets.forEach(tx::notifyThreadSnapshotChanged);
    executionRoots.forEach(tx::notifyExecutionTree);
    return targets.size();
  }

  /** 校验并返回按 ID 升序的删除目标：去重、树锁、存在性、Join 引用与存活子 Thread 都在锁定依赖事实前拒绝。 */
  private List<Long> requireDeletableThreads(List<Long> threadIds) {
    List<Long> targets = List.copyOf(threadIds).stream().sorted().toList();
    requireNoDuplicateTargets(targets);
    for (Long threadId : targets) {
      tx.requireLocked(LockKey.thread(threadId));
      if (!tx.isInLockedTree(threadId)) {
        throw new IllegalStateException("thread " + threadId + " is not in a locked tree");
      }
    }
    if (targets.isEmpty()) {
      return targets;
    }
    requireThreadsExist(targets);
    requireNoJoinReferences(targets);
    requireNoSurvivingChildren(targets);
    return targets;
  }

  private static void requireNoDuplicateTargets(List<Long> targets) {
    for (int i = 1; i < targets.size(); i++) {
      if (targets.get(i).equals(targets.get(i - 1))) {
        throw new IllegalArgumentException(
            "duplicate thread id " + targets.get(i) + " must not be deleted twice");
      }
    }
  }

  private void requireThreadsExist(List<Long> targets) {
    for (Long threadId : targets) {
      tx.threads()
          .find(threadId)
          .orElseThrow(
              () -> new IllegalArgumentException("thread " + threadId + " does not exist"));
    }
  }

  /** 仍被 Join 引用的 Thread 不能删除：Join 事实只随子 Thread 的深删除一起消失。 */
  private void requireNoJoinReferences(List<Long> targets) {
    for (Long threadId : targets) {
      List<Long> referencingJoinIds =
          tx.queryList(
              """
              select invocation_id
              from harness_thread_join
              where child_thread_id = ? or parent_thread_id = ?
              limit 1
              """,
              (rs, rowNum) -> rs.getObject("invocation_id", Long.class),
              threadId,
              threadId);
      if (!referencingJoinIds.isEmpty()) {
        throw new IllegalArgumentException(
            "cannot delete thread referenced by join " + referencingJoinIds.get(0));
      }
    }
  }

  /** 父 Thread 只能与它全部子 Thread 同批删除。 */
  private void requireNoSurvivingChildren(List<Long> targets) {
    Set<Long> targetIds = Set.copyOf(targets);
    for (Long threadId : targets) {
      List<Long> childIds =
          tx.queryList(
              """
              select id
              from harness_thread
              where parent_thread_id = ?
              """,
              (rs, rowNum) -> rs.getObject("id", Long.class),
              threadId);
      for (Long childId : childIds) {
        if (!targetIds.contains(childId)) {
          throw new IllegalArgumentException(
              "cannot delete parent thread "
                  + threadId
                  + " while child thread "
                  + childId
                  + " still exists");
        }
      }
    }
  }

  /** 逐 Thread 锁定全部命令行，使命令回写与深删除在同一锁阶梯内互斥。 */
  private void lockCommands(List<Long> targets) {
    for (Long threadId : targets) {
      List<ThreadCommand> commands =
          TurnAuthorizationStore.queryCommands(
              tx,
              """
              select *
              from harness_thread_command
              where thread_id = ?
              order by sequence
              for update
              """,
              threadId);
      for (ThreadCommand command : commands) {
        tx.lockResource(LockKey.command(command.threadId(), command.sequence()));
      }
    }
  }

  /** Driver 私有事实的锁与它返回的 Work 目标由 Driver 自己定义，Harness 只按它给出的顺序处理。 */
  private List<WorkTarget> lockDriverFacts(
      List<Long> targets, DriverThreadDeletion driverDeletion) {
    Objects.requireNonNull(driverDeletion, "driverDeletion");
    return driverDeletion.lockForDeletion(tx, targets);
  }

  /** 按稳定 Tool 锁序锁定全部 ToolInvocation；锁不到的调用已不存在，不参与后续删除。 */
  private List<ToolInvocation> lockTools(List<Long> targets) {
    List<ToolInvocation> tools = new ArrayList<>();
    for (Long threadId : targets) {
      tools.addAll(
          tx.queryList(
              "select * from harness_tool_invocation where thread_id = ?",
              PostgresqlHarnessRows.TOOL_INVOCATION,
              threadId));
    }
    tools.sort(PostgresqlHarnessTransaction.TOOL_LOCK_ORDER);
    List<ToolInvocation> lockedTools = new ArrayList<>(tools.size());
    for (ToolInvocation tool : tools) {
      tx.tools().lock(tool.id()).ifPresent(lockedTools::add);
    }
    return lockedTools;
  }

  /**
   * 按稳定 id 升序锁定目标 Thread 的全部 ShellJob，并显式拒绝任何未结束任务。
   *
   * <p>正常收敛路径下已交付且退出已确认的 ShellJob 已被删除，此处单次索引扫描直接返回空，不增加多余查询。
   */
  private List<Long> lockSettledShellJobs(List<Long> targets) {
    List<ShellJobStateRow> jobs =
        tx.queryList(
            "select id, status from harness_shell_job where thread_id in ("
                + PostgresqlHarnessTransaction.placeholders(targets.size())
                + ") order by id for update",
            (rs, rowNum) ->
                new ShellJobStateRow(
                    rs.getObject("id", Long.class), ShellJobStatus.valueOf(rs.getString("status"))),
            targets.toArray());
    if (jobs.isEmpty()) {
      return List.of();
    }
    List<Long> lockedIds = new ArrayList<>(jobs.size());
    for (ShellJobStateRow job : jobs) {
      tx.lockResource(LockKey.shellJob(job.id()));
      if (!job.status().terminal()) {
        throw new IllegalStateException(
            "cannot delete thread while unfinished shell job "
                + job.id()
                + " ("
                + job.status()
                + ") still exists");
      }
      lockedIds.add(job.id());
    }
    return lockedIds;
  }

  /** 按稳定 Work 锁序锁定受影响的 Work（Thread、Driver、Tool 与 ShellJob 目标），显式拒绝活动 JOB Work。 */
  private List<WorkTarget> lockWorkTargets(
      List<Long> targets,
      List<WorkTarget> driverTargets,
      List<ToolInvocation> lockedTools,
      List<Long> lockedShellJobIds) {
    List<WorkTarget> workTargets = new ArrayList<>();
    for (Long threadId : targets) {
      workTargets.add(new WorkTarget(WorkTargetType.THREAD, threadId));
      workTargets.add(new WorkTarget(WorkTargetType.JOB_WAIT, threadId));
    }
    workTargets.addAll(driverTargets);
    for (ToolInvocation tool : lockedTools) {
      workTargets.add(new WorkTarget(WorkTargetType.TOOL, tool.id()));
    }
    for (Long jobId : lockedShellJobIds) {
      workTargets.add(new WorkTarget(WorkTargetType.JOB, jobId));
    }
    workTargets.sort(PostgresqlHarnessTransaction.WORK_LOCK_ORDER);
    List<WorkTarget> lockedWorkTargets = new ArrayList<>();
    for (WorkTarget target : workTargets) {
      if (tx.work().lock(target).isPresent()) {
        if (WorkTargetType.JOB.equals(target.type())) {
          throw new IllegalStateException(
              "cannot delete thread while active JOB work " + target.id() + " still exists");
        }
        lockedWorkTargets.add(target);
      }
    }
    return lockedWorkTargets;
  }

  private record ShellJobStateRow(Long id, ShellJobStatus status) {}

  /** 同一执行根只发一次失效：先按根聚合，再在删除成功后按根定点通知。 */
  private Set<Long> executionRoots(List<Long> targets) {
    Set<Long> executionRoots = new LinkedHashSet<>();
    for (Long threadId : targets) {
      executionRoots.add(tx.executionRootOfThread(threadId));
    }
    return executionRoots;
  }

  /** 先删依赖事实再删 Thread：Work、命令、停止回执、Tool、ShellJob、Driver 事实与执行退出都不能留下孤儿行。 */
  private void deleteDependentRows(
      List<Long> targets,
      List<WorkTarget> lockedWorkTargets,
      List<ToolInvocation> lockedTools,
      List<Long> lockedShellJobIds,
      DriverThreadDeletion driverDeletion,
      List<WorkTarget> driverTargets) {
    for (WorkTarget target : lockedWorkTargets) {
      tx.work().delete(target);
    }
    for (Long threadId : targets) {
      tx.updateJdbc("delete from harness_thread_command where thread_id = ?", threadId);
    }
    // Stop 回执只引用 Thread 与 Entry：与 Thread 同批物理删除，避免深删残留孤儿回执。
    tx.updateJdbc(
        "delete from harness_thread_stop_receipt where thread_id in ("
            + PostgresqlHarnessTransaction.placeholders(targets.size())
            + ")",
        targets.toArray());
    if (!lockedTools.isEmpty()) {
      tx.tools().deleteByIds(lockedTools.stream().map(ToolInvocation::id).toList());
    }
    if (!lockedShellJobIds.isEmpty()) {
      int deletedShellJobs =
          tx.updateJdbc(
              "delete from harness_shell_job where id in ("
                  + PostgresqlHarnessTransaction.placeholders(lockedShellJobIds.size())
                  + ")",
              lockedShellJobIds.toArray());
      if (deletedShellJobs != lockedShellJobIds.size()) {
        throw new IllegalStateException(
            "expected to delete "
                + lockedShellJobIds.size()
                + " shell jobs but deleted "
                + deletedShellJobs);
      }
    }
    driverDeletion.deleteLocked(tx, targets, driverTargets);
    // 自引用 parent FK 为 NO ACTION（语句级校验）：同一条 DELETE 可同时包含父与子执行事实。
    // 删除只是 Thread 深删，不是执行退出；先删 execution facts，再删 Thread。
    tx.updateJdbc(
        "delete from harness_execution_exit where thread_id in ("
            + PostgresqlHarnessTransaction.placeholders(targets.size())
            + ")",
        targets.toArray());
  }

  private void deleteThreadRows(List<Long> targets) {
    // Command 与 Driver 清理完毕后才能解除执行锚点。历史快照只供原 Session 的 Entry 解码。
    tx.updateJdbc(
        """
        update harness_control_authorization a
        set updated_at = current_timestamp, history_thread_id = a.thread_id, thread_id = null
        from harness_thread t where t.id = a.thread_id and t.session_id = a.session_id
          and exists (select 1 from harness_thread s where s.session_id = t.session_id
                      and s.root_thread_id <> t.root_thread_id)
          and t.id in (
        """
            + PostgresqlHarnessTransaction.placeholders(targets.size())
            + ")",
        targets.toArray());
    int deletedThreads =
        tx.updateJdbc(
            "delete from harness_thread where id in ("
                + PostgresqlHarnessTransaction.placeholders(targets.size())
                + ")",
            targets.toArray());
    if (deletedThreads != targets.size()) {
      throw new IllegalStateException(
          "expected to delete " + targets.size() + " threads but deleted " + deletedThreads);
    }
  }
}
