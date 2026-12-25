package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.session.Names;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 统一的 Agent 创建原语：子代理 task、插件 Prompt 任务、控制器任务与压缩共用这一条「创建 / 续用 Thread + 一条输入 + 票据 + THREAD Work」路径。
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
   * 在调用方事务内创建（或续用）Thread、写入一条输入并登记票据；{@code preflight} 只作用于全新输入。返回写入或重放后的 Thread。
   *
   * <p>全新执行根与子 Thread 按请求设置校验 Driver。
   */
  public static ThreadState spawn(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      AcceptancePreflight preflight,
      DriverRegistry driverRegistry) {
    return spawn(tx, request, preflight, driverRegistry, false);
  }

  /** Runtime 压缩子执行入口；通用 spawn 不接受维护压缩准入信息。 */
  public static ThreadState spawnCompactionChild(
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

  private static ThreadState spawn(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      AcceptancePreflight preflight,
      DriverRegistry driverRegistry,
      boolean userRequestedCompaction) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(preflight, "preflight");
    Objects.requireNonNull(driverRegistry, "driverRegistry");
    NewThreadCommand command = singleCommand(request);
    if (request.continuation() == null && request.settings().execution() != null) {
      driverRegistry.validate(request.settings().execution());
    }
    if (request.sameSessionBranch() != null) {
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
      SpawnTickets.admit(tx, request, true);
      ThreadState thread =
          ThreadCreations.createSameSessionBranchWithThread(
              tx, request, creationRequestHash, preflight, userRequestedCompaction, driverRegistry);
      SpawnTickets.register(tx, request, thread.id(), thread.nextCommandSequence() - 1);
      return thread;
    }

    return request.continuation() == null
        ? spawnNew(tx, request, command, preflight)
        : spawnOnExisting(tx, request, command, preflight, driverRegistry);
  }

  private static ThreadState spawnNew(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      NewThreadCommand command,
      AcceptancePreflight preflight) {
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
      return replayNew(tx, request, command, existing, creationRequestHash);
    }
    SpawnTickets.admit(tx, request, true);
    ThreadState thread =
        ThreadCreations.createSessionWithThread(
            tx,
            request.sessionId(),
            request.threadId(),
            parentId,
            rootThreadId,
            request.title() == null ? Names.rootThreadName() : request.title(),
            request.settings(),
            request.yoloEnabled(),
            request.kind(),
            effective,
            creationRequestHash,
            command,
            null,
            preflight);
    SpawnTickets.register(tx, request, thread.id(), thread.nextCommandSequence() - 1);
    return thread;
  }

  private static ThreadState replayNew(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      NewThreadCommand command,
      ThreadState existing,
      String creationRequestHash) {
    requireCreationRequest(
        request.sessionId(),
        request.threadId(),
        creationRequestHash,
        existing.sessionId(),
        existing);
    tx.sessions().lockForKeyShare(existing.sessionId()).orElseThrow();
    ThreadState thread =
        tx.threads()
            .lock(request.threadId())
            .orElseThrow(
                () ->
                    DomainException.notFound(
                        "thread", "thread " + request.threadId() + " does not exist"));
    requireCreationRequest(
        request.sessionId(), request.threadId(), creationRequestHash, thread.sessionId(), thread);
    ThreadCommand saved =
        tx.commands()
            .findByIdempotencyKey(thread.id(), command.idempotencyKey())
            .orElseThrow(
                () ->
                    conflict(
                        HarnessConflictReason.IDEMPOTENCY_KEY_REUSED,
                        "initial command is missing on thread " + thread.id()));
    requireReplayCommand(command, saved);
    if (saved.sequence() != 1L) {
      throw new IllegalStateException(
          "initial command sequence must be 1 on thread " + thread.id());
    }
    SpawnTickets.verifyReplay(tx, request, thread.id(), saved.sequence());
    return thread;
  }

  private static ThreadState spawnOnExisting(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      NewThreadCommand command,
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
      throw conflict(
          HarnessConflictReason.STALE_COMMAND_CURSOR,
          "this invocation already appended to its original Job; replay that result");
    }
    if (thread.kind() == ThreadKind.COMPACTION) {
      throw DomainException.validation("threadId", "COMPACTION threads do not accept input");
    }
    var existing = tx.commands().findByIdempotencyKey(thread.id(), command.idempotencyKey());
    if (existing.isPresent()) {
      ThreadCommand saved = existing.get();
      requireReplayCommand(command, saved);
      SpawnTickets.verifyReplay(tx, request, thread.id(), saved.sequence());
      return thread;
    }
    if (thread.executionControl().isStopped()
        && !ExecutionActivity.read(tx, thread, driverRegistry).converged()) {
      throw conflict(
          HarnessConflictReason.EXIT_UNCONFIRMED,
          "thread " + thread.id() + " is stopped and its exit or child joins are not converged");
    }
    if (!thread.headEntryId().equals(request.continuation().expectedHeadEntryId())
        || thread.nextCommandSequence() != request.continuation().expectedNextCommandSequence()) {
      throw conflict(
          HarnessConflictReason.STALE_COMMAND_CURSOR,
          "thread "
              + thread.id()
              + " head/next command sequence does not match the input expectation");
    }
    SpawnTickets.admit(tx, request, false);
    Session session = tx.sessions().find(thread.sessionId()).orElseThrow();
    NewThreadCommand prepared = ThreadCreations.prepareSingle(preflight, session, command);
    ThreadCommand inserted =
        ThreadInputs.accept(
            tx,
            thread,
            prepared.payload(),
            command.idempotencyKey(),
            command.requestHash(),
            null,
            false,
            tx.now());
    SpawnTickets.register(tx, request, thread.id(), inserted.sequence());
    return tx.threads().find(thread.id()).orElseThrow();
  }

  private static NewThreadCommand singleCommand(SpawnRequest request) {
    List<NewThreadCommand> commands = request.commands();
    if (commands.size() != 1 || !isUserLike(commands.getFirst())) {
      throw DomainException.validation(
          "commands", "SpawnRequest command must be exactly one user-like input");
    }
    return commands.getFirst();
  }

  private static boolean isUserLike(NewThreadCommand command) {
    return command.payload() instanceof UserMessageCommandPayload
        || command.payload() instanceof CustomMessageCommandPayload;
  }

  private static void requireCreationRequest(
      UUID sessionId,
      UUID threadId,
      String creationRequestHash,
      UUID actualSessionId,
      ThreadState thread) {
    if (!actualSessionId.equals(sessionId)
        || !thread.creationRequestHash().equals(creationRequestHash)) {
      throw conflict(
          HarnessConflictReason.THREAD_ID_REUSED,
          "thread "
              + threadId
              + " is already associated with a different initial creation request (session "
              + actualSessionId
              + ")");
    }
  }

  private static void requireReplayCommand(NewThreadCommand request, ThreadCommand saved) {
    if (saved.submittedBy() != null || !saved.requestHash().equals(request.requestHash())) {
      throw conflict(
          HarnessConflictReason.IDEMPOTENCY_KEY_REUSED,
          "idempotencyKey " + request.idempotencyKey() + " does not match the accepted request");
    }
  }

  private static boolean countsAsSubagent(JoinDelivery delivery) {
    return delivery == JoinDelivery.NOTIFY_PARENT;
  }

  private static DomainException conflict(HarnessConflictReason reason, String message) {
    return DomainException.conflict(reason.name(), message);
  }
}
