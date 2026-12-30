package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.SubagentQuotaExceededException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.Names;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 子代理委派在 Runtime 内的唯一准入与写入路径；调用方负责先取得规范锁序下的锁。 */
final class SubagentTasks {

  private SubagentTasks() {}

  private static UUID inputKey(SubagentTaskRequest request) {
    return CommandKeyKind.SUBAGENT_INPUT.forInvocation(request.invocationId());
  }

  /** 按 Join 或子 Thread 上幂等键由 invocationId 派生 的命令回放已接受的委派；不要求父仍活动。 */
  static Optional<SubagentTaskReceipt> replay(
      HarnessStore.Transaction tx, SubagentTaskRequest request) {
    Objects.requireNonNull(request, "request");
    var join = tx.joins().find(request.invocationId());
    if (join.isPresent()) {
      ThreadJoin accepted = join.get();
      return Optional.of(
          new SubagentTaskReceipt(
              accepted.childThreadId(), accepted.invocationId(), accepted.title(), false));
    }
    if (request.resumeThreadId() == null) {
      return Optional.empty();
    }
    var saved =
        tx.commands()
            .findByIdempotencyKey(
                request.resumeThreadId(), CommandKeyKind.SUBAGENT_INPUT, inputKey(request));
    if (saved.isEmpty()) {
      return Optional.empty();
    }
    long sequence = saved.get().sequence();
    List<ThreadJoin> prior =
        tx.joins().loadByChild(request.resumeThreadId()).stream()
            .filter(candidate -> candidate.sourceCommandSequence() < sequence)
            .toList();
    if (prior.isEmpty()) {
      throw new IllegalStateException("task append command has no preceding join");
    }
    ThreadJoin original = prior.getLast();
    return Optional.of(
        new SubagentTaskReceipt(
            original.childThreadId(), original.invocationId(), original.title(), true));
  }

  /** 树锁内：先重放；续用子 Thread 上有本父运行中的任务就追加；否则返回空。 */
  static Optional<SubagentTaskReceipt> append(
      HarnessStore.Transaction tx,
      SubagentTaskRequest request,
      Map<Long, ThreadState> locked,
      DriverRegistry drivers) {
    Optional<SubagentTaskReceipt> replayed = replay(tx, request);
    if (replayed.isPresent()) {
      return replayed;
    }
    ThreadState child = resolveResumeChild(request, locked);
    return appendRunning(tx, request, child, locked, drivers);
  }

  /** 锁内依次尝试重放、追加；都不适用时开始新任务。 */
  static SubagentTaskReceipt start(
      HarnessStore.Transaction tx,
      SubagentTaskStart start,
      Map<Long, ThreadState> locked,
      DriverRegistry drivers) {
    SubagentTaskRequest request = start.request();
    Optional<SubagentTaskReceipt> replayed = replay(tx, request);
    if (replayed.isPresent()) {
      return replayed.get();
    }
    ThreadState child = resolveResumeChild(request, locked);
    Optional<SubagentTaskReceipt> appended = appendRunning(tx, request, child, locked, drivers);
    if (appended.isPresent()) {
      return appended.get();
    }
    return startNew(tx, start, child, locked, drivers);
  }

  private static ThreadState resolveResumeChild(
      SubagentTaskRequest request, Map<Long, ThreadState> locked) {
    if (request.resumeThreadId() == null) {
      return null;
    }
    ThreadState child = locked.get(request.resumeThreadId());
    if (child == null) {
      throw new SubagentTaskRejectedException("subagent thread does not exist");
    }
    requireOwnedSubagent(child, request.parentThreadId());
    return child;
  }

  private static Optional<SubagentTaskReceipt> appendRunning(
      HarnessStore.Transaction tx,
      SubagentTaskRequest request,
      ThreadState child,
      Map<Long, ThreadState> locked,
      DriverRegistry drivers) {
    if (child == null) {
      return Optional.empty();
    }

    var live =
        tx.joins().loadIncomplete(child.id()).stream()
            .filter(
                join ->
                    request.parentThreadId().equals(join.parentThreadId())
                        && join.delivery() == JoinDelivery.NOTIFY_PARENT)
            .findFirst();
    if (live.isEmpty()) {
      return Optional.empty();
    }
    if (request.maxTurns() != null) {
      throw new SubagentTaskRejectedException(
          "max_turns does not apply when appending to a running task");
    }
    ThreadState parent = locked.get(request.parentThreadId());
    if (parent == null || parent.executionControl().isStopped()) {
      throw new SubagentTaskRejectedException(
          "parent execution is stopped; cannot append to its subagent");
    }
    if (child.executionControl().isStopped()) {
      throw new SubagentTaskRejectedException(
          "subagent execution is stopped; wait for convergence before continuing");
    }

    TurnIdentity active = ExecutionActivity.read(tx, child, drivers).identity();
    if (active == null) {
      throw new SubagentTaskRejectedException(
          "subagent execution is stopped or its identity is inactive; wait for convergence before continuing");
    }

    UserMessageCommandPayload payload =
        new UserMessageCommandPayload(AgentMessage.user(request.prompt()), active, null, null);
    String commandHash = ThreadCommandPayloadJsonCodec.requestHash(payload);
    Instant now = tx.now();
    ThreadInputs.accept(
        tx,
        child,
        payload,
        CommandKeyKind.SUBAGENT_INPUT,
        inputKey(request),
        commandHash,
        null,
        false,
        now);
    ThreadJoin job = live.get();
    return Optional.of(new SubagentTaskReceipt(child.id(), job.invocationId(), job.title(), true));
  }

  private static SubagentTaskReceipt startNew(
      HarnessStore.Transaction tx,
      SubagentTaskStart start,
      ThreadState resumed,
      Map<Long, ThreadState> locked,
      DriverRegistry drivers) {
    SubagentTaskRequest request = start.request();
    Long parentId = request.parentThreadId();
    ThreadState parent = locked.get(parentId);
    if (parent == null) {
      throw new SubagentTaskRejectedException("join parent does not exist");
    }
    if (parent.executionControl().isStopped()) {
      throw new SubagentTaskRejectedException("join parent is stopped");
    }
    if (!parent.headEntryId().equals(start.parentHeadEntryId())) {
      throw new SubagentTaskRejectedException("join parent no longer accepts this invocation");
    }

    boolean creating = resumed == null;
    if (resumed != null
        && resumed.executionControl().isStopped()
        && !ExecutionActivity.read(tx, resumed, drivers).converged()) {
      throw new SubagentTaskRejectedException(
          "subagent thread is stopped and its exit or child joins are not converged");
    }

    if (tx.joins().countIncompleteChildren(parentId) + 1 > start.maxConcurrentChildren()) {
      throw new SubagentQuotaExceededException("parent join quota exceeded");
    }
    int depth = creating ? locked.size() + 1 : locked.size();
    if (depth > start.maxDepth()) {
      throw new SubagentTaskRejectedException("join depth quota exceeded");
    }
    if (tx.joins().countIncompleteSubagent() + 1 > start.maxConcurrentThreads()) {
      throw new SubagentQuotaExceededException("subagent concurrency quota exceeded");
    }

    long epoch = tx.freezeAuthorizationEpoch();
    Instant now = tx.now();
    ThreadState thread;
    String title;
    if (creating) {
      title = request.title();
      String sessionName = Names.normalize(title);
      Long sessionId = tx.nextId();
      tx.sessions().insert(new Session(sessionId, sessionName, now));
      Long rootEntryId = tx.nextId();
      tx.entries()
          .insert(
              new Entry(
                  rootEntryId,
                  sessionId,
                  null,
                  new RootPayload(new BranchSettings(start.agentId(), null)),
                  now));
      thread =
          new ThreadState(
              request.childThreadId(),
              sessionId,
              parentId,
              rootEntryId,
              null,
              title,
              parent.rootThreadId(),
              null,
              ThreadKind.SUBAGENT,
              null,
              ThreadExecutionControl.RUNNABLE,
              0L,
              1L,
              0,
              now,
              now);
      tx.threads().insert(thread);
    } else {
      thread = resumed;
      title =
          request.title() != null
              ? request.title()
              : tx.joins().loadByChild(thread.id()).getLast().title();
    }

    UserMessageCommandPayload payload =
        Objects.requireNonNull(start.input().apply(thread, epoch), "input payload");
    String commandHash = ThreadCommandPayloadJsonCodec.requestHash(payload);
    ThreadCommand command =
        ThreadInputs.accept(
            tx,
            thread,
            payload,
            CommandKeyKind.SUBAGENT_INPUT,
            inputKey(request),
            commandHash,
            null,
            false,
            now);
    ThreadJoin join =
        new ThreadJoin(
            request.invocationId(),
            parentId,
            thread.id(),
            command.sequence(),
            start.maxTurns(),
            0,
            null,
            null,
            null,
            now,
            now,
            JoinDelivery.NOTIFY_PARENT,
            title,
            request.toolCallId());
    tx.joins().insert(join);
    return new SubagentTaskReceipt(thread.id(), join.invocationId(), join.title(), false);
  }

  private static void requireOwnedSubagent(ThreadState child, Long parentId) {
    if (child.kind() != ThreadKind.SUBAGENT || !Objects.equals(child.parentThreadId(), parentId)) {
      throw new SubagentTaskRejectedException("subagent thread does not belong to this parent");
    }
  }
}
