package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.SpawnQuotaExceededException;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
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
 * <p>精确重放返回原票据；新准入先拒绝子 Thread 上未完成的 {@code SETTLE_OWNER_TURN}，再按父状态、父子配额、执行树深度、全局配额裁决。
 * 登记在源命令写入之后插入票据，并 supersede 同一父/子对上可替换的未完成票据；owner 结算完成后才可新续接。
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
    if (ticket.delivery() == JoinDelivery.NOTIFY_PARENT
        && ticket.toolCallId() != null
        && tx.joins().loadIncomplete(childId).stream()
            .anyMatch(join -> Objects.equals(parentId, join.parentThreadId()))) {
      throw new IllegalArgumentException(
          "This subagent task is still running; results will be delivered automatically.");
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

  /** 停止父 Thread 不再接受新的执行子任务：不能只依赖 head 变化，STOPPED 是持久的拒绝条件。 */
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
    int projectedChildren =
        tx.joins().countIncompleteChildren(parentId)
            - replacedQuotaJoins(tx, childId, parentId)
            + 1;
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
    int projectedGlobal =
        tx.joins().countIncompleteSubagent() - replacedQuotaJoins(tx, childId, parentId) + 1;
    if (projectedGlobal > ticket.budget().maxConcurrentThreads()) {
      throw new SpawnQuotaExceededException("subagent concurrency quota exceeded");
    }
  }

  /** 通过准入后，同一父/子对的可替换未完成票据由新续接原子取代，配额按替换后的有效数量判定。 */
  private static int replacedQuotaJoins(HarnessStore.Transaction tx, UUID childId, UUID parentId) {
    return (int)
        tx.joins().loadIncomplete(childId).stream()
            .filter(
                pending ->
                    parentId.equals(pending.parentThreadId())
                        && countsAsSubagent(pending.delivery()))
            .count();
  }

  private static boolean countsAsSubagent(JoinDelivery delivery) {
    return delivery == JoinDelivery.NOTIFY_PARENT || delivery == JoinDelivery.SETTLE_TOOL_RESULT;
  }

  /** 把票据登记到刚接受的源命令上；{@code ticket} 为空时原样返回。 */
  static AcceptedCommands attach(
      HarnessStore.Transaction tx, AcceptedCommands accepted, SpawnRequest ticket) {
    if (ticket == null) {
      return accepted;
    }
    ThreadJoin existing = tx.joins().find(ticket.ticketId()).orElse(null);
    if (existing != null) {
      if (!accepted.replayed()
          || !existing.childThreadId().equals(accepted.thread().id())
          || !Objects.equals(existing.parentThreadId(), ticket.parentThreadId())
          || !existing.requestHash().equals(ticket.requestHash())
          || !existing.agent().equals(ticket.agent())
          || !existing.title().equals(ticket.title())
          || !Objects.equals(existing.toolCallId(), ticket.toolCallId())
          || !Objects.equals(existing.maxTurns(), ticket.budget().maxTurns())
          || existing.delivery() != ticket.delivery()
          || accepted.acceptedCommands().stream()
              .noneMatch(cmd -> cmd.sequence() == existing.sourceCommandSequence())) {
        throw new IllegalArgumentException("join invocation identity reused");
      }
      return accepted;
    }
    if (accepted.replayed()) {
      throw new IllegalArgumentException("source commands replayed without their join");
    }
    ThreadCommand source = accepted.acceptedCommands().get(accepted.acceptedCommands().size() - 1);
    Instant now = tx.now();
    tx.joins()
        .insert(
            new ThreadJoin(
                ticket.ticketId(),
                ticket.requestHash(),
                ticket.parentThreadId(),
                accepted.thread().id(),
                source.sequence(),
                ticket.agent(),
                ticket.budget().maxTurns(),
                0,
                null,
                null,
                null,
                now,
                now,
                ticket.delivery(),
                null,
                ticket.title(),
                ticket.toolCallId()));
    // 新票据落库后才 supersede 既有未完成票据，保证 superseded_by FK 指向已存在的新行；
    // 旧票据只记录接管身份并保留其 invocation identity 与排队源命令，随后不再占用配额、不再产生重复交付。
    boolean replaced = false;
    if (ticket.parentThreadId() != null) {
      for (ThreadJoin pending : tx.joins().loadIncomplete(accepted.thread().id())) {
        if (!pending.invocationId().equals(ticket.ticketId())
            && ticket.parentThreadId().equals(pending.parentThreadId())) {
          tx.joins().update(pending.superseded(ticket.ticketId(), now));
          replaced = true;
        }
      }
    }
    return accepted.withJoinReplaced(replaced);
  }
}
