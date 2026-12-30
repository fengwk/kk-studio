package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.IdentityPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.CommandStore;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockRank;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** ThreadCommand 聚合的 PostgreSQL 实现。 */
final class PostgresqlCommandStore implements CommandStore {

  private static final String UNCONSUMED_NOTIFICATION_FROM =
      "from harness_thread_command c join harness_entry e on e.id = c.applied_entry_id "
          + "join harness_thread t on t.id = c.thread_id ";

  private static final String UNCONSUMED_NOTIFICATION_PREDICATE =
      """
       and c.kind = 'NOTIFICATION' and c.applied_entry_id is not null
       and ((e.payload #>> '{job,status}' is distinct from 'CANCELLED'
             and e.payload #>> '{job,cancelReason}' is null)
            or (e.payload #>> '{job,cancelReason}' = 'USER' and t.kind = 'SUBAGENT'))
      """;

  private static final String QUEUED_SQL =
      """
      select *
      from harness_thread_command
      where thread_id = ?
        and applied_entry_id is null
        and cancelled_at is null
      order by sequence
      """;

  private final PostgresqlHarnessTransaction tx;

  private record CommandSequenceKey(Long threadId, long sequence) {}

  private record CommandIdempotencyKey(
      Long threadId, CommandKeyKind keyKind, UUID idempotencyKey) {}

  PostgresqlCommandStore(PostgresqlHarnessTransaction tx) {
    this.tx = tx;
  }

  @Override
  public Optional<ThreadCommand> findByIdempotencyKey(Long threadId, UUID idempotencyKey) {
    return findByIdempotencyKey(threadId, CommandKeyKind.EXTERNAL, idempotencyKey);
  }

  @Override
  public Optional<ThreadCommand> findByIdempotencyKey(
      Long threadId, CommandKeyKind keyKind, UUID idempotencyKey) {
    tx.checkOpen();
    Objects.requireNonNull(keyKind, "keyKind");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    return TurnAuthorizationStore.queryCommand(
        tx,
        """
        select *
        from harness_thread_command
        where thread_id = ? and key_kind = ? and idempotency_key = ?
        """,
        threadId,
        keyKind.name(),
        idempotencyKey);
  }

  @Override
  public List<ThreadCommand> loadQueued(Long threadId) {
    tx.checkOpen();
    tx.requireLocked(LockKey.thread(threadId));
    tx.requireCanLockRank(LockRank.COMMAND, threadId);
    List<ThreadCommand> commands =
        TurnAuthorizationStore.queryCommands(tx, QUEUED_SQL + "for update", threadId);
    for (ThreadCommand command : commands) {
      tx.lockResource(LockKey.command(command.threadId(), command.sequence()));
    }
    return commands;
  }

  @Override
  public List<ThreadCommand> listQueued(Long threadId) {
    tx.checkOpen();
    return TurnAuthorizationStore.queryCommands(tx, QUEUED_SQL, threadId);
  }

  @Override
  public List<ThreadCommand> listQueuedBatch(Collection<Long> threadIds) {
    tx.checkOpen();
    List<Long> ids = threadIds.stream().distinct().toList();
    if (ids.isEmpty()) {
      return List.of();
    }
    return TurnAuthorizationStore.queryCommands(
        tx,
        "select * from harness_thread_command where thread_id in ("
            + PostgresqlHarnessTransaction.placeholders(ids.size())
            + ") and applied_entry_id is null and cancelled_at is null order by thread_id, sequence",
        ids.toArray());
  }

  @Override
  public Set<Long> threadsWithUnconsumedNotification(Map<Long, Long> afterByThread) {
    tx.checkOpen();
    if (afterByThread.isEmpty()) {
      return Set.of();
    }
    String values =
        String.join(
            ", ",
            Collections.nCopies(afterByThread.size(), "(cast(? as bigint), cast(? as bigint))"));
    List<Object> params = new ArrayList<>();
    for (var entry : afterByThread.entrySet()) {
      params.add(entry.getKey());
      params.add(entry.getValue());
    }
    List<Long> found =
        tx.queryList(
            "select distinct c.thread_id "
                + UNCONSUMED_NOTIFICATION_FROM
                + "join (values "
                + values
                + ") as w(tid, after_sequence) on c.thread_id = w.tid and c.sequence > w.after_sequence"
                + " where true"
                + UNCONSUMED_NOTIFICATION_PREDICATE,
            (rs, row) -> rs.getObject(1, Long.class),
            params.toArray());
    return Set.copyOf(found);
  }

  @Override
  public List<ThreadCommand> loadAppliedNotificationsAfter(Long threadId, long afterSequence) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return TurnAuthorizationStore.queryCommands(
        tx,
        """
        select *
        from harness_thread_command
        where thread_id = ? and sequence > ?
          and kind = 'NOTIFICATION' and applied_entry_id is not null
        order by sequence
        """,
        threadId,
        afterSequence);
  }

  @Override
  public boolean hasAppliedNotificationAfter(Long threadId, long afterSequence) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    Boolean found =
        tx.queryForObject(
            "select exists(select 1 "
                + UNCONSUMED_NOTIFICATION_FROM
                + "where c.thread_id = ? and c.sequence > ?"
                + UNCONSUMED_NOTIFICATION_PREDICATE
                + ")",
            Boolean.class,
            threadId,
            afterSequence);
    return Boolean.TRUE.equals(found);
  }

  @Override
  public List<ThreadCommand> loadCancelledByRequest(Long threadId, UUID stopRequestId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(stopRequestId, "stopRequestId");
    return TurnAuthorizationStore.queryCommands(
        tx,
        """
        select *
        from harness_thread_command
        where thread_id = ? and stop_request_id = ?
        order by sequence
        """,
        threadId,
        stopRequestId);
  }

  @Override
  public void insert(List<ThreadCommand> commands) {
    tx.checkOpen();
    List<ThreadCommand> copied =
        List.copyOf(commands).stream()
            .sorted(PostgresqlHarnessTransaction.COMMAND_LOCK_ORDER)
            .toList();
    Set<CommandSequenceKey> sequences = new HashSet<>();
    Set<CommandIdempotencyKey> keys = new HashSet<>();
    List<TurnAuthorizationStore.Source> sources = new ArrayList<>();
    for (ThreadCommand command : copied) {
      MillisecondTime.requireMillisecondPrecision(command.cancelledAt());
      MillisecondTime.requireMillisecondPrecision(command.createdAt());
      if (!sequences.add(new CommandSequenceKey(command.threadId(), command.sequence()))) {
        throw new IllegalArgumentException(
            "duplicate command sequence "
                + command.sequence()
                + " on thread "
                + command.threadId());
      }
      if (!keys.add(
          new CommandIdempotencyKey(
              command.threadId(), command.keyKind(), command.idempotencyKey()))) {
        throw new IllegalArgumentException(
            "duplicate idempotencyKey "
                + command.idempotencyKey()
                + " on thread "
                + command.threadId());
      }
      if (command.state() != ThreadCommandState.QUEUED) {
        throw new IllegalArgumentException("inserted commands must be QUEUED");
      }
      var thread =
          tx.threads()
              .find(command.threadId())
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "thread " + command.threadId() + " does not exist"));
      TurnIdentity identity = TurnAuthorizationStore.identityOf(command.payload());
      if (identity != null) {
        // Manual compaction may enqueue the child before the parent's coordination entry exists.
        Long owner = thread.kind() == ThreadKind.COMPACTION ? thread.parentThreadId() : thread.id();
        sources.add(new TurnAuthorizationStore.Source(thread.sessionId(), owner, identity));
      }
      // 锁序 Thread -> commands：enqueue 必须先锁定目标 Thread，且 COMMAND 的树锁例外只对同一执行树生效。
      tx.requireLocked(LockKey.thread(command.threadId()));
      tx.requireCanLockRank(LockRank.COMMAND, command.threadId());
      requireUniqueCommandKey(command);
    }
    TurnAuthorizationStore.persist(tx, sources);
    for (ThreadCommand command : copied) {
      tx.updateJdbc(
          """
          insert into harness_thread_command (
              thread_id, sequence, kind, payload, key_kind, idempotency_key,
              request_hash, applied_entry_id, stop_request_id,
              cancelled_at, created_at, submitted_by_user_id
          ) values (?, ?, ?, cast(? as jsonb), ?, ?, ?, ?, ?, ?, ?, ?)
          """,
          command.threadId(),
          command.sequence(),
          command.type().name(),
          PostgresqlHarnessRows.COMMAND_PAYLOADS.encode(command.payload()),
          command.keyKind().name(),
          command.idempotencyKey(),
          command.requestHash(),
          command.appliedEntryId(),
          command.stopRequestId(),
          PostgresqlHarnessRows.timestamp(command.cancelledAt()),
          PostgresqlHarnessRows.timestamp(command.createdAt()),
          command.submittedBy());
      tx.lockResource(LockKey.command(command.threadId(), command.sequence()));
    }
  }

  @Override
  public void update(List<ThreadCommand> commands) {
    tx.checkOpen();
    List<ThreadCommand> copied =
        List.copyOf(commands).stream()
            .distinct()
            .sorted(PostgresqlHarnessTransaction.COMMAND_LOCK_ORDER)
            .toList();
    ThreadCommand previous = null;
    for (ThreadCommand command : copied) {
      if (previous != null
          && PostgresqlHarnessTransaction.COMMAND_LOCK_ORDER.compare(previous, command) == 0) {
        throw new IllegalArgumentException("conflicting updates for the same command");
      }
      previous = command;
      MillisecondTime.requireMillisecondPrecision(command.cancelledAt());
      MillisecondTime.requireMillisecondPrecision(command.createdAt());
      ThreadCommand stored =
          tx.commands()
              .find(command.threadId(), command.sequence())
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "command "
                              + command.threadId()
                              + "/"
                              + command.sequence()
                              + " does not exist"));
      tx.requireLocked(LockKey.command(command.threadId(), command.sequence()));
      requireSameCommandIdentity(stored, command);
      tx.requireLocked(LockKey.thread(command.threadId()));
      requireValidCommandLifecycle(stored, command);
      requireValidAppliedEntry(stored, command);
    }
    for (ThreadCommand command : copied) {
      int updated =
          tx.updateJdbc(
              """
              update harness_thread_command
              set updated_at = current_timestamp, payload = cast(? as jsonb), applied_entry_id = ?, stop_request_id = ?, cancelled_at = ?
              where thread_id = ? and sequence = ?
              """,
              command.payload() == null
                  ? null
                  : PostgresqlHarnessRows.COMMAND_PAYLOADS.encode(command.payload()),
              command.appliedEntryId(),
              command.stopRequestId(),
              PostgresqlHarnessRows.timestamp(command.cancelledAt()),
              command.threadId(),
              command.sequence());
      tx.requireSingleUpdate(updated, "command", command.threadId() + "/" + command.sequence());
    }
  }

  @Override
  public Optional<ThreadCommand> find(Long threadId, long sequence) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return TurnAuthorizationStore.queryCommand(
        tx,
        "select * from harness_thread_command where thread_id = ? and sequence = ?",
        threadId,
        sequence);
  }

  private void requireUniqueCommandKey(ThreadCommand command) {
    Boolean sequenceExists =
        tx.queryForObject(
            """
            select exists (
                select 1
                from harness_thread_command
                where thread_id = ? and sequence = ?
            )
            """,
            Boolean.class,
            command.threadId(),
            command.sequence());
    if (Boolean.TRUE.equals(sequenceExists)) {
      throw new IllegalArgumentException(
          "command sequence "
              + command.sequence()
              + " already used on thread "
              + command.threadId());
    }
    Boolean clientExists =
        tx.queryForObject(
            """
            select exists (
                select 1
                from harness_thread_command
                where thread_id = ? and key_kind = ? and idempotency_key = ?
            )
            """,
            Boolean.class,
            command.threadId(),
            command.keyKind().name(),
            command.idempotencyKey());
    if (Boolean.TRUE.equals(clientExists)) {
      throw new IllegalArgumentException(
          "idempotencyKey "
              + command.idempotencyKey()
              + " already used on thread "
              + command.threadId());
    }
  }

  /**
   * {@code appliedEntryId}（若有）必须与命令类型精确匹配：{@code NOTIFICATION} 必须引用自身结构化内容完全一致的 NOTIFICATION
   * Entry；其它命令必须引用本 Thread 拥有的 TURN_START 或原生启动/终止事实 Entry（不得借用同 Session 的任意 Entry）。
   */
  private void requireValidAppliedEntry(ThreadCommand stored, ThreadCommand command) {
    Long appliedEntryId = command.appliedEntryId();
    if (appliedEntryId == null || stored.appliedEntryId() != null) {
      return;
    }
    Entry applied = tx.requireExistingEntry(appliedEntryId);
    ThreadState thread =
        tx.threads()
            .find(command.threadId())
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "thread " + command.threadId() + " does not exist"));
    if (!applied.sessionId().equals(thread.sessionId())) {
      throw new IllegalArgumentException("applied entry must be in the command thread's session");
    }
    if (command.type().isNotification()) {
      if (!(applied.payload() instanceof NotificationPayload notification)
          || !(stored.payload() instanceof NotificationCommandPayload submitted)) {
        throw new IllegalArgumentException(
            "NOTIFICATION command must apply its own NOTIFICATION entry");
      }
      if (!notification.equals(submitted.notification())) {
        throw new IllegalArgumentException(
            "NOTIFICATION applied entry must match the command payload");
      }
      return;
    }
    if (!(applied.payload() instanceof IdentityPayload turnStart)
        || !command.threadId().equals(turnStart.ownerThreadId())) {
      throw new IllegalArgumentException(
          "applied entry must be a TURN_START or native launch/terminal entry owned by the command thread");
    }
  }

  private static void requireValidCommandLifecycle(ThreadCommand stored, ThreadCommand command) {
    if (stored.appliedEntryId() != null || stored.cancelledAt() != null) {
      if (!Objects.equals(stored.appliedEntryId(), command.appliedEntryId())
          || !Objects.equals(stored.stopRequestId(), command.stopRequestId())
          || !Objects.equals(stored.cancelledAt(), command.cancelledAt())) {
        throw new IllegalArgumentException(
            "terminal commands must be updated exactly idempotently");
      }
      return;
    }
    boolean applied = command.appliedEntryId() != null;
    boolean cancelled = command.cancelledAt() != null;
    if (applied == cancelled) {
      throw new IllegalArgumentException(
          "queued commands may only transition to APPLIED or CANCELLED");
    }
  }

  private static void requireSameCommandIdentity(ThreadCommand stored, ThreadCommand command) {
    if (!stored.threadId().equals(command.threadId())
        || stored.type() != command.type()
        || (command.appliedEntryId() == null
            && !Objects.equals(stored.payload(), command.payload()))
        || stored.keyKind() != command.keyKind()
        || !stored.idempotencyKey().equals(command.idempotencyKey())
        || !stored.requestHash().equals(command.requestHash())
        || stored.sequence() != command.sequence()
        || !stored.createdAt().equals(command.createdAt())
        || !Objects.equals(stored.submittedBy(), command.submittedBy())) {
      throw new IllegalArgumentException(
          "command identity (thread/payload/keyKind/idempotencyKey/requestHash/sequence/createdAt/submittedBy) must not change");
    }
  }
}
