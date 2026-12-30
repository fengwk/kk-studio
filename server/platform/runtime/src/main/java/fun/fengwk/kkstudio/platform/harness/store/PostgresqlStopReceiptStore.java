package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.SqlArrayValue;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.thread.CancelledThreadInput;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.StopReceiptStore;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Stop 回执聚合的 PostgreSQL 实现。 */
final class PostgresqlStopReceiptStore implements StopReceiptStore {

  private static final RowMapper<StopReceiptIdentity> STOP_RECEIPT_IDENTITY =
      (resultSet, rowNumber) ->
          new StopReceiptIdentity(
              PostgresqlHarnessRows.id(resultSet, "thread_id"),
              resultSet.getObject("stop_request_id", UUID.class),
              PostgresqlHarnessRows.id(resultSet, "stop_boundary_entry_id"),
              JobCancelReason.valueOf(resultSet.getString("cancel_reason")),
              PostgresqlHarnessRows.id(resultSet, "actor_id"),
              PostgresqlHarnessRows.id(resultSet, "control_id"));

  private final PostgresqlHarnessTransaction tx;

  private record StopReceiptKey(Long threadId, UUID stopRequestId) {}

  private record StopReceiptIdentity(
      Long threadId,
      UUID stopRequestId,
      Long stopBoundaryEntryId,
      JobCancelReason cancelReason,
      Long actorId,
      Long controlId) {}

  PostgresqlStopReceiptStore(PostgresqlHarnessTransaction tx) {
    this.tx = tx;
  }

  @Override
  public void insertReceipts(
      Long rootThreadId, UUID rootStopRequestId, List<StoppedThreadReceipt> receipts) {
    tx.checkOpen();
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    Objects.requireNonNull(rootStopRequestId, "rootStopRequestId");
    tx.requireLocked(LockKey.thread(rootThreadId));
    List<StoppedThreadReceipt> copied = List.copyOf(receipts);
    if (copied.isEmpty()) {
      throw new IllegalArgumentException("stop receipts must not be empty");
    }
    Set<StopReceiptKey> keys = new HashSet<>();
    boolean rootReceiptPresent = false;
    for (StoppedThreadReceipt receipt : copied) {
      tx.requireLocked(LockKey.thread(receipt.threadId()));
      if (!keys.add(new StopReceiptKey(receipt.threadId(), receipt.stopRequestId()))) {
        throw new IllegalArgumentException(
            "duplicate stop receipt " + receipt.threadId() + "/" + receipt.stopRequestId());
      }
      requireThreadInStopSubtree(receipt.threadId(), rootThreadId);
      if (receipt.threadId().equals(rootThreadId)) {
        rootReceiptPresent = true;
        if (!receipt.stopRequestId().equals(rootStopRequestId)) {
          throw new IllegalArgumentException(
              "root stop receipt must carry the root stop request id " + rootStopRequestId);
        }
      }
      if (receipt.stopBoundaryEntryId() != null) {
        requireStopBoundary(receipt.threadId(), receipt.stopBoundaryEntryId());
      }
      requireReceiptMatchesCancelledCommands(receipt);
    }
    if (!rootReceiptPresent) {
      throw new IllegalArgumentException(
          "stop receipt set must contain the root thread receipt " + rootThreadId);
    }
    for (StoppedThreadReceipt receipt : copied) {
      tx.updateJdbc(
          """
          insert into harness_thread_stop_receipt (
              thread_id, stop_request_id, root_thread_id, root_stop_request_id,
              stop_boundary_entry_id, cancel_reason, actor_id, control_id, created_at
          ) values (?, ?, ?, ?, ?, ?, ?, ?, date_trunc('milliseconds', statement_timestamp()))
          """,
          receipt.threadId(),
          receipt.stopRequestId(),
          rootThreadId,
          rootStopRequestId,
          receipt.stopBoundaryEntryId(),
          receipt.cancelReason().name(),
          receipt.actorId(),
          receipt.controlId());
    }
  }

  /** 回执上的取消计数与输入必须来自 command 表的同一 Stop 事实；回执只持久化身份与停止边界。 */
  private void requireReceiptMatchesCancelledCommands(StoppedThreadReceipt receipt) {
    List<ThreadCommand> cancelled =
        tx.commands().loadCancelledByRequest(receipt.threadId(), receipt.stopRequestId());
    if (cancelled.size() != receipt.cancelledCommandCount()) {
      throw new IllegalArgumentException(
          "stop receipt cancelledCommandCount "
              + receipt.cancelledCommandCount()
              + " does not match "
              + cancelled.size()
              + " cancelled commands on thread "
              + receipt.threadId());
    }
    List<CancelledThreadInput> derived = cancelledInputs(cancelled);
    if (derived.size() != receipt.cancelledInputs().size()) {
      throw new IllegalArgumentException(
          "stop receipt cancelledInputs do not match cancelled commands on thread "
              + receipt.threadId());
    }
    for (int index = 0; index < derived.size(); index++) {
      CancelledThreadInput expected = receipt.cancelledInputs().get(index);
      CancelledThreadInput actual = derived.get(index);
      // payload 的权威形态是 command 行序列化后的形态；这里只校验身份字段，避免把未规范化的入参误判为不一致。
      if (expected.sequence() != actual.sequence()
          || !expected.idempotencyKey().equals(actual.idempotencyKey())
          || expected.payload().type() != actual.payload().type()) {
        throw new IllegalArgumentException(
            "stop receipt cancelledInputs do not match cancelled commands on thread "
                + receipt.threadId());
      }
    }
  }

  /** 按 sequence 升序还原被取消的人工输入（USER_MESSAGE）；其它类型不退草稿。 */
  private static List<CancelledThreadInput> cancelledInputs(List<ThreadCommand> cancelled) {
    return cancelled.stream()
        .filter(command -> command.payload() instanceof UserMessageCommandPayload)
        .map(
            command ->
                new CancelledThreadInput(
                    command.sequence(), command.idempotencyKey(), command.payload()))
        .toList();
  }

  /**
   * 回执所属 Thread 必须位于 {@code rootThreadId} 的停止子树内（{@code rootThreadId} 是其祖先或自身）。Stop 的作用域是目标
   * 子树，不要求目标是执行树的根，因此中间节点也是合法停止目标。
   */
  private void requireThreadInStopSubtree(Long threadId, Long rootThreadId) {
    if (!tx.threads().findAncestorChain(threadId).contains(rootThreadId)) {
      throw new IllegalArgumentException(
          "thread " + threadId + " is not in the stop subtree rooted at " + rootThreadId);
    }
  }

  /**
   * 停止边界必须是该 Thread Session 内的 {@link StopPayload} 控制 Entry，或关闭其自有 Turn 的 STOPPED TURN_END； 任意其它
   * Entry 或属于其它 Thread/Session 的边界均被拒绝。
   */
  private void requireStopBoundary(Long threadId, Long stopBoundaryEntryId) {
    ThreadState thread =
        tx.threads()
            .find(threadId)
            .orElseThrow(
                () -> new IllegalArgumentException("thread " + threadId + " does not exist"));
    Entry boundary = tx.requireExistingEntry(stopBoundaryEntryId);
    if (!boundary.sessionId().equals(thread.sessionId())) {
      throw new IllegalArgumentException("stop boundary must be in the receipt thread's session");
    }
    if (boundary.payload() instanceof StopPayload stop) {
      if (threadId.equals(stop.ownerThreadId())) {
        return;
      }
      throw new IllegalArgumentException("stop boundary owner must match receipt thread");
    }
    if (!(boundary.payload() instanceof TurnEndPayload end)
        || end.outcome() != TurnEndOutcome.STOPPED) {
      throw new IllegalArgumentException(
          "stop boundary must be a STOP control or STOPPED TurnEnd entry: " + stopBoundaryEntryId);
    }
    Entry turnStart = tx.requireExistingEntry(end.turnStartEntryId());
    if (!(turnStart.payload() instanceof TurnStartPayload start)
        || !threadId.equals(start.ownerThreadId())) {
      throw new IllegalArgumentException(
          "stop boundary must close a turn owned by thread " + threadId);
    }
  }

  @Override
  public Optional<StoppedThreadReceipt> findByBoundary(Long threadId, Long stopBoundaryEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(stopBoundaryEntryId, "stopBoundaryEntryId");
    return tx.queryOne(
            """
            select thread_id, stop_request_id, stop_boundary_entry_id, cancel_reason, actor_id, control_id
            from harness_thread_stop_receipt
            where thread_id = ? and stop_boundary_entry_id = ?
            """,
            STOP_RECEIPT_IDENTITY,
            threadId,
            stopBoundaryEntryId)
        .map(this::toReceipt);
  }

  @Override
  public Optional<StoppedThreadReceipt> findReceipt(Long threadId, UUID stopRequestId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(stopRequestId, "stopRequestId");
    return tx.queryOne(
            """
            select thread_id, stop_request_id, stop_boundary_entry_id, cancel_reason, actor_id, control_id
            from harness_thread_stop_receipt
            where thread_id = ? and stop_request_id = ?
            """,
            STOP_RECEIPT_IDENTITY,
            threadId,
            stopRequestId)
        .map(this::toReceipt);
  }

  @Override
  public List<StoppedThreadReceipt> loadByThread(Long threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return toReceipts(
        tx.queryList(
            """
            select thread_id, stop_request_id, stop_boundary_entry_id, cancel_reason, actor_id, control_id
            from harness_thread_stop_receipt
            where thread_id = ?
            order by created_at, stop_request_id
            """,
            STOP_RECEIPT_IDENTITY,
            threadId));
  }

  @Override
  public List<StoppedThreadReceipt> loadByRootRequest(Long rootThreadId, UUID rootStopRequestId) {
    tx.checkOpen();
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    Objects.requireNonNull(rootStopRequestId, "rootStopRequestId");
    return toReceipts(
        tx.queryList(
            """
            select thread_id, stop_request_id, stop_boundary_entry_id, cancel_reason, actor_id, control_id
            from harness_thread_stop_receipt
            where root_thread_id = ? and root_stop_request_id = ?
            order by thread_id
            """,
            STOP_RECEIPT_IDENTITY,
            rootThreadId,
            rootStopRequestId));
  }

  private List<StoppedThreadReceipt> toReceipts(List<StopReceiptIdentity> identities) {
    if (identities.isEmpty()) {
      return List.of();
    }
    // Pair the keys positionally; the same request UUID can belong to different threads.
    List<ThreadCommand> cancelled =
        TurnAuthorizationStore.queryCommands(
            tx,
            """
            select c.* from harness_thread_command c
            join unnest(?::bigint[], ?::uuid[]) as r(thread_id, stop_request_id)
              using (thread_id, stop_request_id)
            order by c.thread_id, c.sequence
            """,
            new SqlArrayValue(
                "bigint", identities.stream().map(StopReceiptIdentity::threadId).toArray()),
            new SqlArrayValue(
                "uuid", identities.stream().map(StopReceiptIdentity::stopRequestId).toArray()));
    Map<StopReceiptKey, List<ThreadCommand>> byReceipt = new HashMap<>();
    for (ThreadCommand command : cancelled) {
      var key = new StopReceiptKey(command.threadId(), command.stopRequestId());
      byReceipt.computeIfAbsent(key, ignored -> new ArrayList<>()).add(command);
    }
    return identities.stream()
        .map(
            identity ->
                toReceipt(
                    identity,
                    byReceipt.getOrDefault(
                        new StopReceiptKey(identity.threadId(), identity.stopRequestId()),
                        List.of())))
        .toList();
  }

  private StoppedThreadReceipt toReceipt(StopReceiptIdentity identity) {
    return toReceipt(
        identity,
        tx.commands().loadCancelledByRequest(identity.threadId(), identity.stopRequestId()));
  }

  private static StoppedThreadReceipt toReceipt(
      StopReceiptIdentity identity, List<ThreadCommand> cancelled) {
    return new StoppedThreadReceipt(
        identity.threadId(),
        identity.stopRequestId(),
        identity.stopBoundaryEntryId(),
        cancelled.size(),
        cancelledInputs(cancelled),
        identity.cancelReason(),
        identity.actorId(),
        identity.controlId());
  }
}
