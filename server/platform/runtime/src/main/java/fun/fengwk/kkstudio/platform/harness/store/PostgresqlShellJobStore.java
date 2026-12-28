package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.RowMapper;

import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits.Admission;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.store.ShellJobStore;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

final class PostgresqlShellJobStore implements ShellJobStore {
  private static final RowMapper<ShellJob> ROW =
      (rs, row) ->
          new ShellJob(
              rs.getObject("id", UUID.class),
              rs.getObject("thread_id", UUID.class),
              rs.getObject("turn_start_entry_id", UUID.class),
              EnvironmentId.of(rs.getObject("environment_id", UUID.class)),
              rs.getString("tool_call_id"),
              rs.getString("title"),
              rs.getString("request"),
              ShellJobStatus.valueOf(rs.getString("status")),
              rs.getString("cancel_reason") == null
                  ? null
                  : ShellJobCancelReason.valueOf(rs.getString("cancel_reason")),
              rs.getString("result"),
              rs.getObject("delivery_command_sequence", Long.class),
              time(rs, "created_at"),
              time(rs, "updated_at"),
              time(rs, "started_at"),
              time(rs, "ended_at"),
              time(rs, "deadline_at"));
  private final PostgresqlHarnessTransaction tx;

  PostgresqlShellJobStore(PostgresqlHarnessTransaction tx) {
    this.tx = tx;
  }

  @Override
  public Admission insert(ShellJob job) {
    tx.checkOpen();
    Objects.requireNonNull(job, "job");
    tx.requireLocked(LockKey.thread(job.threadId()));
    if (job.status() != ShellJobStatus.READY
        || job.cancelReason() != null
        || job.deliveryCommandSequence() != null) {
      throw new IllegalArgumentException("new shell job must be an uncancelled READY job");
    }
    var thread = tx.threads().find(job.threadId()).orElseThrow();
    var entry = tx.entries().find(job.turnStartEntryId()).orElseThrow();
    if (!(entry.payload() instanceof TurnStartPayload)
        || !tx.entries().isAncestor(thread.headEntryId(), job.turnStartEntryId())) {
      throw new IllegalArgumentException("shell job TURN_START must belong to its thread history");
    }
    if (tx.queryForObject(
            "select count(*) from harness_shell_job where thread_id = ? and status in ('READY','RUNNING')",
            Long.class,
            job.threadId())
        >= ShellJobLimits.PER_THREAD) {
      return Admission.THREAD_LIMIT;
    }
    // 无环境准入锁：32 是 Daemon 默认 64 个调用名额的一半，允许并发登记短暂超额。
    if (tx.queryForObject(
            "select count(*) from harness_shell_job where environment_id = ? and status in ('READY','RUNNING')",
            Long.class,
            job.environmentId().value())
        >= ShellJobLimits.PER_ENVIRONMENT) {
      return Admission.ENVIRONMENT_LIMIT;
    }
    tx.requireCanLock(LockKey.shellJob(job.id()));
    tx.updateJdbc(
        """
        insert into harness_shell_job (id, thread_id, turn_start_entry_id, environment_id,
          tool_call_id, title, request, status, created_at, updated_at, deadline_at)
        values (?, ?, ?, ?, ?, ?, ?::jsonb, 'READY', ?, ?, ?)
        """,
        job.id(),
        job.threadId(),
        job.turnStartEntryId(),
        job.environmentId().value(),
        job.toolCallId(),
        job.title(),
        job.request(),
        PostgresqlHarnessRows.timestamp(job.createdAt()),
        PostgresqlHarnessRows.timestamp(job.updatedAt()),
        PostgresqlHarnessRows.timestamp(job.deadlineAt()));
    tx.lockResource(LockKey.shellJob(job.id()));
    return Admission.ACCEPTED;
  }

  @Override
  public Optional<ShellJob> find(UUID id) {
    tx.checkOpen();
    return tx.queryOne(
        "select * from harness_shell_job where id = ?", ROW, Objects.requireNonNull(id, "id"));
  }

  @Override
  public Optional<ShellJob> lockForUpdate(UUID id) {
    Optional<ShellJob> found = find(id);
    if (found.isEmpty()) {
      return found;
    }
    tx.requireLocked(LockKey.thread(found.orElseThrow().threadId()));
    tx.requireCanLock(LockKey.shellJob(id));
    Optional<ShellJob> locked =
        tx.queryOne("select * from harness_shell_job where id = ? for update", ROW, id);
    if (locked.isPresent()) {
      tx.lockResource(LockKey.shellJob(id));
    }
    return locked;
  }

  @Override
  public List<ShellJob> loadUnfinishedByThreads(Collection<UUID> threadIds) {
    tx.checkOpen();
    List<UUID> ids = threadIds.stream().distinct().toList();
    if (ids.isEmpty()) {
      return List.of();
    }
    return tx.queryList(
        "select * from harness_shell_job where thread_id in ("
            + PostgresqlHarnessTransaction.placeholders(ids.size())
            + ") and status in ('READY','RUNNING') order by thread_id, id",
        ROW,
        ids.toArray());
  }

  @Override
  public List<ShellJob> loadUnfinished(UUID threadId) {
    tx.checkOpen();
    return tx.queryList(
        "select * from harness_shell_job where thread_id = ? and status in ('READY','RUNNING') order by id",
        ROW,
        Objects.requireNonNull(threadId, "threadId"));
  }

  @Override
  public List<ShellJob> loadOverdue(Instant cutoff, int limit) {
    tx.checkOpen();
    return tx.queryList(
        """
        select j.* from harness_shell_job j
        where j.status in ('READY','RUNNING') and j.deadline_at <= ?
          and not exists (select 1 from durable_work w where w.target_kind = 'JOB'
            and w.target_id = j.id and w.lease_until > ?)
        order by j.deadline_at, j.id limit ?
        """,
        ROW,
        Timestamp.from(cutoff),
        Timestamp.from(tx.now()),
        limit);
  }

  @Override
  public void update(ShellJob job) {
    tx.checkOpen();
    tx.requireLocked(LockKey.thread(job.threadId()));
    tx.requireLocked(LockKey.shellJob(job.id()));
    var previous = find(job.id()).orElseThrow();
    job.validateUpdateFrom(previous);
    if (previous.status() != job.status() || previous.cancelReason() != job.cancelReason()) {
      tx.notifyThreadSnapshotChanged(job.threadId());
    }
    PostgresqlHarnessTransaction.requireSingleUpdate(
        tx.updateJdbc(
            """
            update harness_shell_job set status = ?, cancel_reason = ?, result = ?::jsonb,
              delivery_command_sequence = ?, updated_at = ?, started_at = ?, ended_at = ? where id = ?
            """,
            job.status().name(),
            job.cancelReason() == null ? null : job.cancelReason().name(),
            job.result(),
            job.deliveryCommandSequence(),
            PostgresqlHarnessRows.timestamp(job.updatedAt()),
            PostgresqlHarnessRows.timestamp(job.startedAt()),
            PostgresqlHarnessRows.timestamp(job.endedAt()),
            job.id()),
        "shell job",
        job.id());
  }

  @Override
  public void delete(UUID id) {
    ShellJob job = find(id).orElseThrow();
    tx.requireLocked(LockKey.thread(job.threadId()));
    tx.requireLocked(LockKey.shellJob(id));
    PostgresqlHarnessTransaction.requireSingleUpdate(
        tx.updateJdbc("delete from harness_shell_job where id = ?", id), "shell job", id);
  }

  private static Instant time(ResultSet rs, String name) throws SQLException {
    Timestamp value = rs.getTimestamp(name);
    return value == null ? null : value.toInstant();
  }
}
