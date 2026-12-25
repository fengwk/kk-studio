package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.SpawnQuotaExceededException;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 任务票据（Join）的唯一准入与登记路径：{@link AgentSpawner} 的新建与续用两条路径共用，调用方已持有规范锁序下的全部锁。
 *
 * <p>精确重放核对原票据；新准入先拒绝子 Thread 上未完成的 {@code SETTLE_OWNER_TURN}，再按父状态、父子配额、执行树深度、全局配额裁决。
 * 登记在源命令写入之后插入票据。
 */
final class SpawnTickets {

  private SpawnTickets() {}

  /**
   * 票据准入。{@code creating} 表示本次新建子 Thread（深度比父链多一层）；续用既有 Thread 时深度就是其自身祖先链长度。{@code ticket}
   * 为空表示没有票据（用户直接输入），不做任何裁决。
   */
  static void admit(HarnessStore.Transaction tx, SpawnRequest ticket, boolean creating) {
    if (ticket == null) {
      return;
    }
    UUID childId = ticket.threadId();
    UUID parentId = ticket.parentThreadId();
    requireNoOwnerSettlement(tx, childId);
    if (ticket.parentThreadId() != null
        && tx.joins().loadIncomplete(childId).stream()
            .anyMatch(join -> Objects.equals(parentId, join.parentThreadId()))) {
      throw DomainException.conflict(
          HarnessConflictReason.STALE_COMMAND_CURSOR.name(),
          "child acquired a running Job; retry append acceptance under the tree lock");
    }
    if (parentId != null) {
      ThreadState parent =
          tx.threads()
              .find(parentId)
              .orElseThrow(() -> new IllegalArgumentException("join parent does not exist"));
      if (countsAsSubagent(ticket.delivery())) {
        requireParentAcceptsInvocation(parent, ticket);
        requireChildQuota(tx, ticket, childId, parentId);
      }
    }
    requireDepthQuota(tx, ticket, childId, parentId, creating);
    if (parentId != null && countsAsSubagent(ticket.delivery())) {
      requireGlobalQuota(tx, ticket, childId, parentId);
    }
  }

  /** owner 的结算票据不能被续接接管；exact replay 已在调用准入前完成身份校验并返回。 */
  private static void requireNoOwnerSettlement(HarnessStore.Transaction tx, UUID childId) {
    if (tx.joins().loadIncomplete(childId).stream()
        .anyMatch(pending -> pending.delivery() == JoinDelivery.SETTLE_OWNER_TURN)) {
      throw new IllegalArgumentException("child has an unfinished owner settlement");
    }
  }

  /** 停止父 Thread 不接受新的执行子任务：不能只依赖 head 变化，STOPPED 是持久的拒绝条件。 */
  private static void requireParentAcceptsInvocation(ThreadState parent, SpawnRequest ticket) {
    if (parent.executionControl().isStopped()) {
      throw new IllegalArgumentException("join parent is stopped");
    }
    if (!parent.headEntryId().equals(ticket.expectedParentHeadEntryId())) {
      throw new IllegalArgumentException("join parent no longer accepts this invocation");
    }
  }

  private static void requireChildQuota(
      HarnessStore.Transaction tx, SpawnRequest ticket, UUID childId, UUID parentId) {
    int projectedChildren = tx.joins().countIncompleteChildren(parentId) + 1;

    if (projectedChildren > ticket.budget().maxConcurrentChildren()) {
      throw new SpawnQuotaExceededException("parent join quota exceeded");
    }
  }

  private static void requireDepthQuota(
      HarnessStore.Transaction tx,
      SpawnRequest ticket,
      UUID childId,
      UUID parentId,
      boolean creating) {
    List<UUID> chain =
        tx.threads().findAncestorChain(creating && parentId != null ? parentId : childId);
    int depth = creating ? chain.size() + 1 : chain.size();
    if (depth > ticket.budget().maxDepth()) {
      throw new IllegalArgumentException("join depth quota exceeded");
    }
  }

  private static void requireGlobalQuota(
      HarnessStore.Transaction tx, SpawnRequest ticket, UUID childId, UUID parentId) {
    int projectedGlobal = tx.joins().countIncompleteSubagent() + 1;
    if (projectedGlobal > ticket.budget().maxConcurrentThreads()) {
      throw new SpawnQuotaExceededException("subagent concurrency quota exceeded");
    }
  }

  private static boolean countsAsSubagent(JoinDelivery delivery) {
    return delivery == JoinDelivery.NOTIFY_PARENT;
  }

  /** 在刚写入的源命令上登记新票据。 */
  static void register(
      HarnessStore.Transaction tx, SpawnRequest ticket, UUID childThreadId, long sourceSequence) {
    if (tx.joins().find(ticket.ticketId()).isPresent()) {
      throw new IllegalArgumentException("join invocation identity reused");
    }
    Instant now = tx.now();
    tx.joins()
        .insert(
            new ThreadJoin(
                ticket.ticketId(),
                ticket.requestHash(),
                ticket.parentThreadId(),
                childThreadId,
                sourceSequence,
                ticket.budget().maxTurns(),
                0,
                null,
                null,
                null,
                now,
                now,
                ticket.delivery(),
                ticket.title() == null
                    ? tx.joins().loadByChild(childThreadId).getLast().title()
                    : ticket.title(),
                ticket.toolCallId()));
  }

  /** 重放源命令时核对其原票据一致，不新建或改写票据。 */
  static void verifyReplay(
      HarnessStore.Transaction tx, SpawnRequest ticket, UUID childThreadId, long sourceSequence) {
    ThreadJoin existing = tx.joins().find(ticket.ticketId()).orElse(null);
    if (existing == null) {
      throw new IllegalArgumentException("source command replayed without its join");
    }
    if (!existing.childThreadId().equals(childThreadId)
        || !Objects.equals(existing.parentThreadId(), ticket.parentThreadId())
        || !existing.requestHash().equals(ticket.requestHash())
        || !Objects.equals(existing.title(), ticket.title())
        || !Objects.equals(existing.toolCallId(), ticket.toolCallId())
        || !Objects.equals(existing.maxTurns(), ticket.budget().maxTurns())
        || existing.delivery() != ticket.delivery()
        || existing.sourceCommandSequence() != sourceSequence) {
      throw new IllegalArgumentException("join invocation identity reused");
    }
  }
}
