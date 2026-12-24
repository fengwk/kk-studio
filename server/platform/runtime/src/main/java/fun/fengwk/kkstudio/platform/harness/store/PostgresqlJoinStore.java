package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.ChildJobFacts;
import fun.fengwk.kkstudio.harness.spi.store.JoinStore;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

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
    if (join.parentThreadId() != null && tx.threads().find(join.parentThreadId()).isEmpty()) {
      throw new IllegalArgumentException("join parent thread does not exist");
    }
    if (join.matched() || join.deliveryCommandSequence() != null || join.reminderTurn() != 0) {
      throw new IllegalArgumentException("new join must be unmatched");
    }
    tx.requireLocked(LockKey.thread(join.childThreadId()));
    tx.updateJdbc(
        """
        insert into harness_thread_join (
            invocation_id, request_hash, parent_thread_id, child_thread_id,
            source_command_sequence, max_turns, reminder_turn,
            terminal_entry_id, final_answer_entry_id, delivery_command_sequence,
            created_at, updated_at, delivery, title, tool_call_id
        ) values (?, ?, ?, ?, ?, ?, ?, null, null, null, ?, ?, ?, ?, ?)
        """,
        join.invocationId(),
        join.requestHash(),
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
    if (join.parentThreadId() != null) {
      tx.notifyThreadSnapshotChanged(join.parentThreadId());
      if (isIncompleteForParent(join)) {
        tx.notifyExecutionTree(tx.executionRootOfThread(join.parentThreadId()));
      }
    }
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
        with recursive jobs as materialized (
          select j.invocation_id, j.child_thread_id, t.head_entry_id, t.execution_control,
                 c.applied_entry_id
          from harness_thread_join j
          join harness_thread t on t.id = j.child_thread_id
          join harness_thread_command c on c.thread_id = j.child_thread_id
            and c.sequence = j.source_command_sequence
          where j.parent_thread_id = ? and j.terminal_entry_id is null
            and j.delivery = 'NOTIFY_PARENT'
        ), history as (
          select j.child_thread_id, j.applied_entry_id, e.id, e.parent_entry_id, e.kind, e.payload, 0 as depth, true as in_job
          from jobs j join harness_entry e on e.id = j.head_entry_id
          where j.applied_entry_id is not null
          union all
          select h.child_thread_id, h.applied_entry_id, e.id, e.parent_entry_id, e.kind, e.payload, h.depth + 1, h.in_job and h.id <> h.applied_entry_id
          from history h join harness_entry e on e.id = h.parent_entry_id
          where h.in_job or h.kind <> 'TURN_START'
        )
        select j.child_thread_id, j.execution_control = 'STOPPED' as stopped,
          (select coalesce(execution.settings ->> 'modelId', execution.settings ->> 'model')
           from history h
           cross join lateral (select h.payload #> '{settings,execution,settings}' as settings) execution
           where h.child_thread_id = j.child_thread_id and h.kind = 'TURN_START'
             and h.payload ->> 'ownerThreadId' = j.child_thread_id::text
           order by h.depth limit 1) as model,
          (select case when execution.settings ->> 'modelId' is not null
             then h.payload #>> '{identity,agent,ownerId}' || ':' || (execution.settings ->> 'modelId')
             else null end
           from history h
           cross join lateral (select h.payload #> '{settings,execution,settings}' as settings) execution
           where h.child_thread_id = j.child_thread_id and h.kind = 'TURN_START'
             and h.payload ->> 'ownerThreadId' = j.child_thread_id::text
           order by h.depth limit 1) as model_identity,
          (select count(*)::int from history h where h.child_thread_id = j.child_thread_id
             and h.in_job and h.kind = 'TURN_START' and h.payload ->> 'reason' not in ('COMPACTION','STOP')) as turns,
          ((select count(*) from history h where h.child_thread_id = j.child_thread_id
             and h.in_job and h.kind = 'MESSAGE' and h.payload #>> '{message,role}' = 'TOOL')
           + (select count(*) from harness_tool_invocation t where t.thread_id = j.child_thread_id))::int as tool_calls,
          tool.call ->> 'toolName' as tool_name, tool.call ->> 'argumentsJson' as arguments_json,
          case when coalesce((select h.payload ->> 'continueModel' from history h
              where h.child_thread_id = j.child_thread_id and h.kind in ('TURN_START','TURN_END')
              order by h.depth limit 1), 'true') = 'false'
            then nullif((select count(*)::int from harness_thread_join c
              where c.parent_thread_id = j.child_thread_id and c.terminal_entry_id is null
                and c.delivery = 'NOTIFY_PARENT'), 0) end as waiting_jobs
        from jobs j
        left join lateral (select t.call from harness_tool_invocation t
          where t.thread_id = j.child_thread_id and t.status = 'RUNNING'
          order by t.created_at, t.id limit 1) tool on true
        """,
        (rs, row) ->
            new ChildJobFacts(
                PostgresqlHarnessRows.uuid(rs, "child_thread_id"),
                rs.getBoolean("stopped"),
                rs.getString("model"),
                rs.getString("model_identity"),
                rs.getInt("turns"),
                rs.getInt("tool_calls"),
                rs.getString("tool_name"),
                rs.getString("arguments_json"),
                (Integer) rs.getObject("waiting_jobs")),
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
  public int countIncompleteSubagent() {
    tx.checkOpen();
    Integer count =
        tx.queryForObject(
            """
            select count(*)
            from harness_thread_join
            where parent_thread_id is not null and terminal_entry_id is null
              and delivery = 'NOTIFY_PARENT'
            """,
            Integer.class);
    return count != null ? count : 0;
  }

  /**
   * 已冻结的 Join 回执必须与子 Thread 历史一致：terminal 与子 Thread 当前 head 必须在同一 branch（互为祖先）； terminal 是 TurnEnd
   * 时其 Turn 必须由子 Thread 拥有；final answer 是 ASSISTANT MESSAGE 时必须位于源命令应用 Entry 之后、terminal 路径上。共享
   * store 契约允许 opaque 占位 Entry，因此非 TurnEnd/非 ASSISTANT 的占位仅做同 Session 校验。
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
      requireTurnEndOwnedBy(end, childThreadId);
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
  private void requireTurnEndOwnedBy(TurnEndPayload end, UUID ownerThreadId) {
    Entry turnStart = tx.requireExistingEntry(end.turnStartEntryId());
    if (!(turnStart.payload() instanceof TurnStartPayload start)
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
      if (join.parentThreadId() != null) {
        tx.notifyThreadSnapshotChanged(join.parentThreadId());
        if (isIncompleteForParent(old) != isIncompleteForParent(join)) {
          tx.notifyExecutionTree(tx.executionRootOfThread(join.parentThreadId()));
        }
      }
    }
  }

  /** 0 行更新有两种来源：行已被删除，或前像已被并发改写。后者是并发冲突，必须与「不存在」区分，否则排障会把并发写竞争误读成数据缺失。 */
  private static boolean isIncompleteForParent(ThreadJoin join) {
    return join.parentThreadId() != null && join.terminalEntryId() == null;
  }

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
      boolean parentAlsoDeleted =
          join.parentThreadId() == null || deleting.contains(join.parentThreadId());
      if (!parentAlsoDeleted
          && (!join.matched()
              || (join.delivery() == JoinDelivery.NOTIFY_PARENT
                  && join.deliveryCommandSequence() == null))) {
        throw new IllegalArgumentException(
            "cannot delete join pending delivery " + join.invocationId());
      }
      pendingDelete.add(join.invocationId());
      affectedThreadIds.add(join.childThreadId());
      if (join.parentThreadId() != null) {
        affectedThreadIds.add(join.parentThreadId());
      }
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
