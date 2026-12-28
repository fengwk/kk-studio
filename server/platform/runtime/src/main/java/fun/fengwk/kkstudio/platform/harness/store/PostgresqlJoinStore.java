package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.ChildJobFacts;
import fun.fengwk.kkstudio.harness.spi.store.JoinStore;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** ThreadJoin 聚合的 PostgreSQL 实现。 */
final class PostgresqlJoinStore implements JoinStore {

  private final PostgresqlHarnessTransaction tx;

  PostgresqlJoinStore(PostgresqlHarnessTransaction tx) {
    this.tx = tx;
  }

  @Override
  public void lockAdmission() {
    tx.checkOpen();
    tx.lockJoinAdmission();
  }

  @Override
  public void insert(ThreadJoin join) {
    tx.checkOpen();
    Objects.requireNonNull(join, "join");
    if (tx.threads().find(join.childThreadId()).isEmpty()) {
      throw new IllegalArgumentException("join child thread does not exist");
    }
    if (tx.threads().find(join.parentThreadId()).isEmpty()) {
      throw new IllegalArgumentException("join parent thread does not exist");
    }
    if (join.matched() || join.deliveryCommandSequence() != null || join.reminderTurn() != 0) {
      throw new IllegalArgumentException("new join must be unmatched");
    }
    tx.requireLocked(LockKey.thread(join.childThreadId()));
    tx.updateJdbc(
        """
        insert into harness_thread_join (
            invocation_id, parent_thread_id, child_thread_id,
            source_command_sequence, max_turns, reminder_turn,
            terminal_entry_id, final_answer_entry_id, delivery_command_sequence,
            created_at, updated_at, delivery, title, tool_call_id
        ) values (?, ?, ?, ?, ?, ?, null, null, null, ?, ?, ?, ?, ?)
        """,
        join.invocationId(),
        join.parentThreadId(),
        join.childThreadId(),
        join.sourceCommandSequence(),
        join.maxTurns(),
        join.reminderTurn(),
        PostgresqlHarnessRows.timestamp(join.createdAt()),
        PostgresqlHarnessRows.timestamp(join.updatedAt()),
        join.delivery().name(),
        join.title(),
        join.toolCallId());
    tx.notifyThreadSnapshotChanged(join.childThreadId());
    tx.notifyThreadSnapshotChanged(join.parentThreadId());
    tx.notifyExecutionTree(tx.executionRootOfThread(join.parentThreadId()));
  }

  @Override
  public Optional<ThreadJoin> find(UUID invocationId) {
    tx.checkOpen();
    Objects.requireNonNull(invocationId, "invocationId");
    return tx.queryOne(
        "select * from harness_thread_join where invocation_id = ?",
        PostgresqlHarnessRows.JOIN,
        invocationId);
  }

  @Override
  public List<ThreadJoin> loadByChild(UUID childThreadId) {
    tx.checkOpen();
    return tx.queryList(
        "select * from harness_thread_join where child_thread_id = ? order by source_command_sequence",
        PostgresqlHarnessRows.JOIN,
        childThreadId);
  }

  @Override
  public List<ThreadJoin> loadIncomplete(UUID childThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(childThreadId, "childThreadId");
    return tx.queryList(
        """
        select * from harness_thread_join
        where child_thread_id = ? and terminal_entry_id is null
        order by created_at, invocation_id
        """,
        PostgresqlHarnessRows.JOIN,
        childThreadId);
  }

  @Override
  public List<ThreadJoin> loadIncompleteChildren(UUID parentThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(parentThreadId, "parentThreadId");
    return tx.queryList(
        """
        select * from harness_thread_join
        where parent_thread_id = ? and terminal_entry_id is null and delivery = 'NOTIFY_PARENT'
        order by created_at, invocation_id
        """,
        PostgresqlHarnessRows.JOIN,
        parentThreadId);
  }

  @Override
  public List<ChildJobFacts> loadChildJobFacts(UUID parentThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(parentThreadId, "parentThreadId");
    return tx.queryList(
        """
        select t.id as child_thread_id, t.execution_control = 'STOPPED' as stopped,
          (case when c.applied_entry_id is null then 0
            else he.path_turn_count - coalesce(ap.path_turn_count, 0) end)::int as turns,
          (case when c.applied_entry_id is null then 0
            else he.path_tool_call_count - coalesce(ap.path_tool_call_count, 0) end)::int as tool_calls,
          tool.call ->> 'toolName' as tool_name, tool.call ->> 'argumentsJson' as arguments_json,
          (select count(*)::int from harness_thread_join cj
            where cj.parent_thread_id = t.id and cj.terminal_entry_id is null
              and cj.delivery = 'NOTIFY_PARENT') as child_joins,
          (select count(*)::int from harness_shell_job sj
            where sj.thread_id = t.id and sj.status in ('READY', 'RUNNING')) as shell_jobs
        from harness_thread_join j
        join harness_thread t on t.id = j.child_thread_id
        join harness_entry he on he.id = t.head_entry_id
        join harness_thread_command c on c.thread_id = j.child_thread_id
          and c.sequence = j.source_command_sequence
        left join harness_entry ae on ae.id = c.applied_entry_id
        left join harness_entry ap on ap.id = ae.parent_entry_id
        left join lateral (select ti.call from harness_tool_invocation ti
          where ti.thread_id = t.id and ti.status = 'RUNNING'
          order by ti.created_at, ti.id limit 1) tool on true
        where j.parent_thread_id = ? and j.terminal_entry_id is null
          and j.delivery = 'NOTIFY_PARENT'
        """,
        (rs, row) ->
            new ChildJobFacts(
                PostgresqlHarnessRows.uuid(rs, "child_thread_id"),
                rs.getBoolean("stopped"),
                rs.getInt("turns"),
                rs.getInt("tool_calls"),
                rs.getString("tool_name"),
                rs.getString("arguments_json"),
                rs.getInt("child_joins"),
                rs.getInt("shell_jobs")),
        parentThreadId);
  }

  @Override
  public int countIncompleteChildren(UUID parentThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(parentThreadId, "parentThreadId");
    Integer count =
        tx.queryForObject(
            """
            select count(*)
            from harness_thread_join
            where parent_thread_id = ? and terminal_entry_id is null
              and delivery = 'NOTIFY_PARENT'
            """,
            Integer.class,
            parentThreadId);
    return count != null ? count : 0;
  }

  @Override
  public Map<UUID, Integer> countIncompleteChildrenByParent(Collection<UUID> parentIds) {
    tx.checkOpen();
    List<UUID> ids = parentIds.stream().distinct().toList();
    if (ids.isEmpty()) {
      return Map.of();
    }
    return tx
        .queryList(
            "select parent_thread_id, count(*)::int as n from harness_thread_join"
                + " where parent_thread_id in ("
                + PostgresqlHarnessTransaction.placeholders(ids.size())
                + ") and terminal_entry_id is null and delivery = 'NOTIFY_PARENT'"
                + " group by parent_thread_id",
            (rs, row) -> Map.entry(rs.getObject("parent_thread_id", UUID.class), rs.getInt("n")),
            ids.toArray())
        .stream()
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  @Override
  public boolean hasIncompleteOwnerChild(UUID parentThreadId) {
    tx.checkOpen();
    Objects.requireNonNull(parentThreadId, "parentThreadId");
    Boolean found =
        tx.queryForObject(
            """
            select exists(
              select 1
              from harness_thread_join
              where parent_thread_id = ? and terminal_entry_id is null
                and delivery = 'SETTLE_OWNER_TURN'
            )
            """,
            Boolean.class,
            parentThreadId);
    return Boolean.TRUE.equals(found);
  }

  @Override
  public Set<UUID> parentIdsWithIncompleteOwnerChild(Collection<UUID> parentIds) {
    tx.checkOpen();
    List<UUID> ids = parentIds.stream().distinct().toList();
    if (ids.isEmpty()) {
      return Set.of();
    }
    return new HashSet<>(
        tx.queryList(
            "select distinct parent_thread_id from harness_thread_join"
                + " where parent_thread_id in ("
                + PostgresqlHarnessTransaction.placeholders(ids.size())
                + ") and terminal_entry_id is null and delivery = 'SETTLE_OWNER_TURN'",
            (rs, row) -> rs.getObject(1, UUID.class),
            ids.toArray()));
  }

  @Override
  public int countIncompleteSubagent() {
    tx.checkOpen();
    Integer count =
        tx.queryForObject(
            """
            select count(*)
            from harness_thread_join
            where terminal_entry_id is null
              and delivery = 'NOTIFY_PARENT'
            """,
            Integer.class);
    return count != null ? count : 0;
  }

  /**
   * 已冻结的 Join 回执必须与子 Thread 历史一致：terminal 与子 Thread 当前 head 必须在同一 branch（互为祖先）； terminal 是 TurnEnd
   * 时其 Turn 必须由子 Thread 拥有（纯停止控制边界 STOP Entry 或占位 Entry 只须满足同 Session 与分支一致）；final answer 是
   * ASSISTANT MESSAGE 时必须位于源命令应用 Entry 之后、terminal 路径上。
   */
  private void requireValidJoinReceipt(ThreadJoin join) {
    if (join.terminalEntryId() == null) {
      return;
    }
    UUID childThreadId = join.childThreadId();
    ThreadState child =
        tx.threads()
            .find(childThreadId)
            .orElseThrow(
                () -> new IllegalArgumentException("thread " + childThreadId + " does not exist"));
    EntryPath terminalPath = tx.entries().loadPath(join.terminalEntryId());
    EntryPath childPath = tx.entries().loadPath(child.headEntryId());
    if (indexOfEntry(childPath, join.terminalEntryId()) < 0
        && indexOfEntry(terminalPath, child.headEntryId()) < 0) {
      throw new IllegalArgumentException(
          "join terminal entry must be on the child thread branch: " + join.terminalEntryId());
    }
    if (terminalPath.head().payload() instanceof TurnEndPayload end) {
      requireStartOwnedBy(end.turnStartEntryId(), childThreadId);
    } else if (terminalPath.head().payload() instanceof CompactionEndPayload end) {
      requireStartOwnedBy(end.compactionStartEntryId(), childThreadId);
    }
    if (join.finalAnswerEntryId() == null) {
      return;
    }
    Entry finalAnswer = tx.requireExistingEntry(join.finalAnswerEntryId());
    if (!finalAnswer.sessionId().equals(child.sessionId())) {
      throw new IllegalArgumentException("join final answer must be in the child thread's session");
    }
    if (!(finalAnswer.payload() instanceof MessagePayload message)
        || message.message().role() != AgentMessageRole.ASSISTANT) {
      return;
    }
    ThreadCommand source =
        tx.commands().find(childThreadId, join.sourceCommandSequence()).orElse(null);
    UUID appliedStart = source == null ? null : source.appliedEntryId();
    if (appliedStart == null) {
      throw new IllegalArgumentException("join final answer requires an applied source command");
    }
    int startIndex = indexOfEntry(terminalPath, appliedStart);
    if (startIndex < 0) {
      throw new IllegalArgumentException(
          "join source applied entry must be on the terminal path: " + appliedStart);
    }
    int finalIndex = indexOfEntry(terminalPath, join.finalAnswerEntryId());
    if (finalIndex <= startIndex) {
      throw new IllegalArgumentException(
          "join final answer entry must follow the applied source entry");
    }
  }

  /** TurnEnd 引用的 TurnStart 必须由指定 Thread 拥有。 */
  private void requireStartOwnedBy(UUID startEntryId, UUID ownerThreadId) {
    Entry source = tx.requireExistingEntry(startEntryId);
    if (!(source.payload() instanceof HistoryStartPayload start)
        || !ownerThreadId.equals(start.ownerThreadId())) {
      throw new IllegalArgumentException(
          "join terminal turn must be owned by the child thread " + ownerThreadId);
    }
  }

  private static int indexOfEntry(EntryPath path, UUID entryId) {
    List<Entry> entries = path.entries();
    for (int i = 0; i < entries.size(); i++) {
      if (entries.get(i).id().equals(entryId)) {
        return i;
      }
    }
    return -1;
  }

  @Override
  public void update(ThreadJoin join) {
    tx.checkOpen();
    Objects.requireNonNull(join, "join");
    tx.requireLocked(LockKey.thread(join.childThreadId()));
    ThreadJoin old =
        tx.joins()
            .find(join.invocationId())
            .orElseThrow(
                () -> new IllegalArgumentException("join not found: " + join.invocationId()));
    ThreadJoin.validateTransition(old, join);
    requireValidJoinReceipt(join);
    int updated =
        tx.updateJdbc(
            """
        update harness_thread_join
        set terminal_entry_id = ?, final_answer_entry_id = ?,
            delivery_command_sequence = ?, reminder_turn = ?,
            updated_at = ?
        where invocation_id = ? and terminal_entry_id is not distinct from ?
          and delivery_command_sequence is not distinct from ?
        """,
            join.terminalEntryId(),
            join.finalAnswerEntryId(),
            join.deliveryCommandSequence(),
            join.reminderTurn(),
            PostgresqlHarnessRows.timestamp(join.updatedAt()),
            join.invocationId(),
            old.terminalEntryId(),
            old.deliveryCommandSequence());
    if (updated != 1) {
      throw joinUpdateFailure(join);
    }
    if (!old.equals(join)) {
      tx.notifyThreadSnapshotChanged(join.childThreadId());
      tx.notifyThreadSnapshotChanged(join.parentThreadId());
      if (old.matched() != join.matched()) {
        tx.notifyExecutionTree(tx.executionRootOfThread(join.parentThreadId()));
      }
    }
  }

  /** 0 行更新有两种来源：行已被删除，或前像已被并发改写。后者是并发冲突，必须与「不存在」区分，否则排障会把并发写竞争误读成数据缺失。 */
  private RuntimeException joinUpdateFailure(ThreadJoin join) {
    if (tx.joins().find(join.invocationId()).isPresent()) {
      return new IllegalStateException(
          "join " + join.invocationId() + " changed concurrently; reload it and retry");
    }
    return new IllegalArgumentException("join " + join.invocationId() + " does not exist");
  }

  @Override
  public int deleteForThreads(List<UUID> threadIds) {
    tx.checkOpen();
    Objects.requireNonNull(threadIds, "threadIds");
    List<UUID> copied = List.copyOf(threadIds);
    Set<UUID> deleting = Set.copyOf(copied);
    for (UUID threadId : copied) {
      tx.requireLocked(LockKey.thread(threadId));
      if (!tx.isInLockedTree(threadId)) {
        throw new IllegalStateException("thread " + threadId + " is not in a locked tree");
      }
    }
    List<ThreadJoin> joins =
        tx.queryList(
            "select * from harness_thread_join where child_thread_id in ("
                + PostgresqlHarnessTransaction.placeholders(copied.size())
                + ")",
            PostgresqlHarnessRows.JOIN,
            copied.toArray());
    List<UUID> pendingDelete = new ArrayList<>();
    Set<UUID> affectedThreadIds = new LinkedHashSet<>();
    for (ThreadJoin join : joins) {
      boolean parentAlsoDeleted = deleting.contains(join.parentThreadId());
      if (!parentAlsoDeleted
          && (!join.matched()
              || (join.delivery() == JoinDelivery.NOTIFY_PARENT
                  && join.deliveryCommandSequence() == null))) {
        throw new IllegalArgumentException(
            "cannot delete join pending delivery " + join.invocationId());
      }
      pendingDelete.add(join.invocationId());
      affectedThreadIds.add(join.childThreadId());
      affectedThreadIds.add(join.parentThreadId());
    }
    if (pendingDelete.isEmpty()) {
      return 0;
    }
    int deleted =
        tx.updateJdbc(
            "delete from harness_thread_join where invocation_id in ("
                + PostgresqlHarnessTransaction.placeholders(pendingDelete.size())
                + ")",
            pendingDelete.toArray());
    for (UUID threadId : affectedThreadIds) {
      tx.notifyThreadSnapshotChanged(threadId);
    }
    return deleted;
  }
}
