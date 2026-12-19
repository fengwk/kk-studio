package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * HarnessRuntime 内部的同步 acceptCommands 控制面。
 *
 * <p>在既有 Thread 上接受 Commands 并登记 Work。校验与有序重放分别由 {@link AcceptCommandsValidation} 和 {@link
 * AcceptCommandsReplay} 负责。
 */
final class AcceptCommandsControl {

  private final HarnessStore store;
  private final DriverRegistry driverRegistry;

  AcceptCommandsControl(HarnessStore store, DriverRegistry driverRegistry) {
    this.store = Objects.requireNonNull(store, "store");
    this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry");
  }

  AcceptedCommands acceptCommands(AcceptCommandsCommand command, AcceptancePreflight preflight) {
    Objects.requireNonNull(command, "command");
    Objects.requireNonNull(preflight, "preflight");
    List<NewThreadCommand> commands = command.commands();
    return acceptOnThread(command.target(), commands, command.submittedBy(), preflight);
  }

  private AcceptedCommands acceptOnThread(
      AcceptCommandsTarget.Thread target,
      List<NewThreadCommand> commands,
      UUID submittedBy,
      AcceptancePreflight preflight) {
    return store.transaction(
        tx -> {
          ThreadTreeLocking.LockedAncestors locked =
              ThreadTreeLocking.lockTreeAndAncestors(tx, target.threadId(), false, null);
          ThreadState thread = locked.threads.get(target.threadId());
          if (thread == null) {
            throw DomainException.notFound(
                "thread", "thread " + target.threadId() + " does not exist");
          }
          return acceptOnLockedThread(
              tx, thread, target, commands, preflight, null, submittedBy, driverRegistry);
        });
  }

  /**
   * THREAD 路径的事务内主体：调用方已按规范锁序锁定树与目标 Thread。{@code ticket} 非空表示本次接受同时登记任务票据（{@link AgentSpawner}
   * 续用既有 Thread），票据的准入与登记复用 {@link SpawnTickets}；用户直接输入恒为 null。
   */
  static AcceptedCommands acceptOnLockedThread(
      HarnessStore.Transaction tx,
      ThreadState thread,
      AcceptCommandsTarget.Thread target,
      List<NewThreadCommand> commands,
      AcceptancePreflight preflight,
      SpawnRequest ticket,
      UUID submittedBy,
      DriverRegistry driverRegistry) {
    if (thread.kind() == ThreadKind.COMPACTION) {
      throw DomainException.validation("threadId", "COMPACTION threads do not accept input");
    }
    boolean genuineUserInput = AcceptCommandsValidation.isGenuineUserInput(commands);
    boolean cursorFreeBatch =
        ticket == null && AcceptCommandsCommand.isPureUserMessageBatch(commands);
    if (cursorFreeBatch == target.hasCursor()) {
      throw DomainException.validation(
          "target",
          cursorFreeBatch
              ? "expectedHeadEntryId and expectedNextCommandSequence must be omitted for a single USER_MESSAGE batch"
              : "expectedHeadEntryId and expectedNextCommandSequence are required for this command batch");
    }
    // exact replay 查找必须先于 cursor/preflight admission；纯消息 replay 也不依赖 head 变化。
    Optional<AcceptedCommands> replay =
        AcceptCommandsReplay.findThreadReplay(
            tx, target, commands, thread, cursorFreeBatch, submittedBy);
    if (replay.isPresent()) {
      return SpawnTickets.attach(tx, replay.get(), ticket);
    }
    if (AcceptCommandsValidation.resumeStoppedTarget(thread, genuineUserInput)
        && !AcceptCommandsValidation.resumeConverged(tx, thread)) {
      throw conflict(
          HarnessConflictReason.EXIT_UNCONFIRMED,
          "thread " + thread.id() + " is stopped and its exit or child joins are not converged");
    }
    AcceptCommandsValidation.validateThreadBatchAdmission(target, thread, cursorFreeBatch);
    AcceptCommandsValidation.validateBatchShape("Thread", commands, false);
    BranchSettings currentSettings = tx.entries().loadBranchSettings(thread.headEntryId());
    AcceptCommandsValidation.validateExecutionCommandsOnThread(
        currentSettings, commands, driverRegistry);
    // 票据请求（带父）由统一 spawn 在写前校验为恰一条末尾 user-like；此处保留既有 THREAD target 的形状规则。
    SpawnTickets.admit(tx, ticket, false);
    Instant now = tx.now();
    Session session = tx.sessions().find(thread.sessionId()).orElseThrow();
    List<NewThreadCommand> prepared =
        preflight.prepare(session, commands, List.of(), currentSettings);
    AcceptCommandsValidation.requirePreflightShape(commands, prepared);
    long nextSeq = thread.nextCommandSequence();
    List<ThreadCommand> allInserted = new ArrayList<>(prepared.size());

    for (int i = 0; i < prepared.size(); i++) {
      NewThreadCommand request = prepared.get(i);
      allInserted.add(
          new ThreadCommand(
              thread.id(),
              nextSeq + i,
              stampAcceptance(request.payload(), now),
              request.idempotencyKey(),
              request.requestHash(),
              null,
              null,
              null,
              now,
              submittedBy));
    }

    tx.commands().insert(allInserted);

    ThreadState advanced =
        AcceptCommandsValidation.resumeStoppedTarget(thread, genuineUserInput)
            ? thread.reserveCommandSequencesAndSetControl(
                allInserted.size(), ThreadExecutionControl.RUNNABLE, now)
            : thread.reserveCommandSequences(allInserted.size(), now);
    tx.threads().update(advanced);

    tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
    return SpawnTickets.attach(
        tx,
        new AcceptedCommands(
            session,
            tx.entries().findRoot(session.id()).orElseThrow(),
            advanced,
            List.copyOf(allInserted),
            false,
            false),
        ticket);
  }

  /** 全新 batch 的共性写入：preflight、插入 Commands、推进 version/next sequence、请求 THREAD Work。 */
  static AcceptedCommands acceptNewCommandsOnThread(
      HarnessStore.Transaction tx,
      ThreadState thread,
      List<NewThreadCommand> requests,
      AcceptancePreflight preflight,
      Instant now,
      BranchSettings branchSettings,
      UUID submittedBy) {
    Session session = tx.sessions().find(thread.sessionId()).orElseThrow();
    List<NewThreadCommand> prepared =
        preflight.prepare(session, requests, List.of(), branchSettings);
    AcceptCommandsValidation.requirePreflightShape(requests, prepared);
    List<ThreadCommand> inserted = new ArrayList<>(prepared.size());
    long nextSequence = thread.nextCommandSequence();
    for (int i = 0; i < prepared.size(); i++) {
      NewThreadCommand request = prepared.get(i);
      inserted.add(
          new ThreadCommand(
              thread.id(),
              nextSequence + i,
              stampAcceptance(request.payload(), now),
              request.idempotencyKey(),
              request.requestHash(),
              null,
              null,
              null,
              now,
              submittedBy));
    }
    tx.commands().insert(inserted);
    ThreadState advanced = thread.reserveCommandSequences(prepared.size(), now);
    tx.threads().update(advanced);
    tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
    return new AcceptedCommands(
        session,
        tx.entries().findRoot(session.id()).orElseThrow(),
        advanced,
        List.copyOf(inserted),
        false,
        false);
  }

  private static ThreadCommandPayload stampAcceptance(ThreadCommandPayload payload, Instant now) {
    if (payload instanceof UserMessageCommandPayload message
        && message.identity() != null
        && message.identity().acceptedAtEpochMillis() == null) {
      var identity = message.identity();
      var stamped =
          new TurnIdentity(
              identity.turnId(),
              identity.actorId(),
              identity.agent(),
              identity.placement(),
              identity.authorizationSource(),
              identity.acceptedHeadEntryId(),
              now.toEpochMilli());
      return new UserMessageCommandPayload(
          message.message(), stamped, message.appendToTurnId(), message.dispatchIdentity());
    }
    return payload;
  }

  private static DomainException conflict(HarnessConflictReason reason, String message) {
    return DomainException.conflict(reason.name(), message);
  }
}
