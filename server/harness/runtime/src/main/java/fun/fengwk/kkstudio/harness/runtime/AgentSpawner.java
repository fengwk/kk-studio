package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 统一的 Agent 创建原语：子代理 task、插件 Prompt 任务、控制器任务与压缩共用这一条「创建 / 续用 Thread + 首批输入 + 票据 + THREAD Work」路径。
 *
 * <p>{@link #spawn} 运行在调用方事务内，<b>假定调用方已按 {@code HarnessStore} 的规范锁序持有全部所需的锁</b>：需要时先取全局 Join
 * 准入锁，再取执行树锁， 再按 Session、Thread 的 UUID 序锁定父链（含续用的目标 Thread）。从零开始的调用方使用 {@link #lockForSpawn}
 * 取得同样的锁集合，已处于树锁内的调用方 （处理器的压缩）直接调用 {@link #spawn}。
 *
 * <p>新建时 Session / ROOT / Thread 经 {@link ThreadCreations#createSessionWithThread} 创建，子 Thread
 * 的有效约束为请求约束与父约束的合并； 续用既有 Thread 时沿用其冻结的创建来源与约束。票据的准入与登记由 {@link SpawnTickets} 唯一承担。
 */
public final class AgentSpawner {

  private AgentSpawner() {}

  /**
   * 获取 {@code request} 所需的全部锁：计额的子任务先取全局 Join 准入锁（即使本次额度 unlimited，否则并发的有限额度请求会在“判定额度 + 创建”之间竞态），
   * 再取执行树锁与父链（及续用目标）的 Session / Thread 锁。
   */
  public static void lockForSpawn(HarnessStore.Transaction tx, SpawnRequest request) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(request, "request");
    if (request.parentThreadId() != null && countsAsSubagent(request.delivery())) {
      tx.joins().lockAdmission();
    }
    if (request.continuation() != null) {
      ThreadTreeLocking.lockTreeAndAncestors(tx, request.threadId(), false, null);
    } else if (request.parentThreadId() != null) {
      // 子身份必须在树锁内复读：并发重放可能在等待锁期间才看到第一次接受。
      ThreadTreeLocking.lockTreeAndAncestors(
          tx, request.parentThreadId(), true, Set.of(request.threadId()));
    } else {
      ThreadTreeLocking.lockTreeAndAncestors(tx, request.threadId(), false, null);
    }
  }

  /**
   * 在调用方事务内创建（或续用）Thread、写入首批命令并登记票据；{@code preflight} 只作用于本批全新命令。
   *
   * <p>与用户直接输入共用同一套 Driver 校验：续用既有 Thread 时按当前分支设置校验 SET_EXECUTION，全新执行根与子 Thread 按请求设置校验。
   */
  public static AcceptedCommands spawn(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      AcceptancePreflight preflight,
      DriverRegistry driverRegistry) {
    return spawn(tx, request, preflight, driverRegistry, false);
  }

  /** Runtime 压缩子执行入口；通用 spawn 不接受维护压缩准入信息。 */
  public static AcceptedCommands spawnCompactionChild(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      DriverRegistry driverRegistry,
      CompactionTrigger trigger) {
    if (request.sameSessionBranch() == null) {
      throw new IllegalArgumentException("compaction child requires a same-session branch");
    }
    return spawn(
        tx,
        request,
        AcceptancePreflight.IDENTITY,
        driverRegistry,
        trigger == CompactionTrigger.USER_REQUEST);
  }

  private static AcceptedCommands spawn(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      AcceptancePreflight preflight,
      DriverRegistry driverRegistry,
      boolean userRequestedCompaction) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(preflight, "preflight");
    Objects.requireNonNull(driverRegistry, "driverRegistry");
    // 统一创建路径复用 accept 的 batch 形状规则，且在任何写入之前拒绝非法请求（含 settings-only / 多输入 / SET 乱序）。
    AcceptCommandsValidation.validateBatchShape("SpawnRequest", request.commands(), true);
    if (request.continuation() == null) {
      AcceptCommandsValidation.validateExecutionCommandsOnNewRoot(
          driverRegistry, request.settings(), request.commands());
    }
    if (request.sameSessionBranch() != null) {
      return spawnSameSessionBranch(
          tx, request, preflight, userRequestedCompaction, driverRegistry);
    }
    var prepared = freezeNotificationDispatch(tx, request, preflight, driverRegistry);
    return request.continuation() == null
        ? spawnNew(tx, request, prepared)
        : spawnOnExisting(tx, request, prepared, driverRegistry);
  }

  private static AcceptancePreflight freezeNotificationDispatch(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      AcceptancePreflight preflight,
      DriverRegistry driverRegistry) {
    if (request.delivery() != JoinDelivery.NOTIFY_PARENT) {
      return preflight;
    }
    // Only a new acceptance calls preflight, after the locked parent head is validated.
    return (session, commands, copiedEntries, settings) -> {
      var parent = tx.threads().find(request.parentThreadId()).orElseThrow();
      var dispatch = TurnAdmission.current(tx, parent, driverRegistry);
      return preflight.prepare(session, commands, copiedEntries, settings).stream()
          .map(
              command ->
                  command.payload() instanceof UserMessageCommandPayload message
                      ? command.withPayload(
                          new UserMessageCommandPayload(
                              message.message(),
                              message.identity(),
                              message.appendToTurnId(),
                              dispatch))
                      : command)
          .toList();
    };
  }

  private static AcceptedCommands spawnNew(
      HarnessStore.Transaction tx, SpawnRequest request, AcceptancePreflight preflight) {
    UUID parentId = request.parentThreadId();
    ThreadState parent = null;
    if (parentId != null) {
      parent =
          tx.threads()
              .find(parentId)
              .orElseThrow(() -> new IllegalArgumentException("join parent does not exist"));
      if (parent.kind() == ThreadKind.COMPACTION) {
        throw new IllegalArgumentException("COMPACTION threads cannot spawn children");
      }
    }
    UUID rootThreadId = parent == null ? request.threadId() : parent.rootThreadId();
    ThreadConstraints effective =
        parent == null ? request.constraints() : request.constraints().merge(parent.constraints());
    String creationRequestHash =
        ThreadCreationRequestHash.forNewSession(
            request.sessionId(),
            request.threadId(),
            request.settings(),
            parentId,
            request.yoloEnabled(),
            request.kind(),
            request.constraints(),
            request.commands());
    ThreadState existing = tx.threads().find(request.threadId()).orElse(null);
    if (existing != null) {
      return SpawnTickets.attach(
          tx,
          AcceptCommandsReplay.replayInitial(
              tx,
              request.sessionId(),
              request.threadId(),
              existing,
              request.commands(),
              creationRequestHash,
              null),
          request);
    }
    SpawnTickets.admit(tx, request, true);
    return SpawnTickets.attach(
        tx,
        ThreadCreations.createSessionWithThread(
            tx,
            request.sessionId(),
            request.threadId(),
            parentId,
            rootThreadId,
            request.settings(),
            request.yoloEnabled(),
            request.kind(),
            effective,
            creationRequestHash,
            request.commands(),
            null,
            preflight),
        request);
  }

  private static AcceptedCommands spawnSameSessionBranch(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      AcceptancePreflight preflight,
      boolean userRequestedCompaction,
      DriverRegistry driverRegistry) {
    SpawnRequest.SameSessionBranch branch = request.sameSessionBranch();
    String creationRequestHash =
        ThreadCreationRequestHash.forSameSessionBranch(
            request.sessionId(),
            branch.startEntryId(),
            request.threadId(),
            request.parentThreadId(),
            request.settings(),
            request.yoloEnabled(),
            request.kind(),
            request.constraints(),
            request.commands());
    ThreadState existing = tx.threads().find(request.threadId()).orElse(null);
    if (existing != null) {
      return SpawnTickets.attach(
          tx,
          AcceptCommandsReplay.replayInitial(
              tx,
              request.sessionId(),
              request.threadId(),
              existing,
              request.commands(),
              creationRequestHash,
              null),
          request);
    }
    SpawnTickets.admit(tx, request, true);
    return SpawnTickets.attach(
        tx,
        ThreadCreations.createSameSessionBranchWithThread(
            tx, request, creationRequestHash, preflight, userRequestedCompaction, driverRegistry),
        request);
  }

  private static AcceptedCommands spawnOnExisting(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      AcceptancePreflight preflight,
      DriverRegistry driverRegistry) {
    ThreadState thread =
        tx.threads()
            .lock(request.threadId())
            .orElseThrow(
                () ->
                    DomainException.notFound(
                        "thread", "thread " + request.threadId() + " does not exist"));
    if (!Objects.equals(request.parentThreadId(), thread.parentThreadId())) {
      throw new IllegalArgumentException("join parent differs from immutable child parent");
    }
    if (request.toolCallId() != null
        && tx.commands()
            .findByIdempotencyKey(thread.id(), TaskAppends.key(request.ticketId()))
            .isPresent()) {
      throw DomainException.conflict(
          HarnessConflictReason.STALE_COMMAND_CURSOR.name(),
          "this invocation already appended to its original Job; replay that result");
    }
    return AcceptCommandsControl.acceptOnLockedThread(
        tx,
        thread,
        new AcceptCommandsTarget.Thread(
            request.threadId(),
            request.continuation().expectedHeadEntryId(),
            request.continuation().expectedNextCommandSequence()),
        request.commands(),
        preflight,
        request,
        null,
        driverRegistry);
  }

  private static boolean countsAsSubagent(JoinDelivery delivery) {
    return delivery == JoinDelivery.NOTIFY_PARENT || delivery == JoinDelivery.SETTLE_TOOL_RESULT;
  }
}
