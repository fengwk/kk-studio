package fun.fengwk.kkstudio.platform.harness.local;

import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore;
import fun.fengwk.kkstudio.harness.local.LocalHistoryHandoff;
import fun.fengwk.kkstudio.harness.local.LocalHistoryWriter;
import fun.fengwk.kkstudio.harness.local.LocalStepCheckpoint;
import fun.fengwk.kkstudio.harness.local.LocalStepFrame;
import fun.fengwk.kkstudio.harness.local.LocalStepProjector;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Route;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.State;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.ExecutionRootSession;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** One Local turn's mutable view inside a fenced journal transaction. */
final class LocalTurnWork {
  final HarnessStore.Transaction tx;
  final HarnessStore store;
  final LocalExecutionStore local;
  LocalExecutionStore.Execution turn;
  ThreadState thread;
  final ExecutionExitFact fact;
  final ObjectNode data;
  final List<ThreadCommand> queued;
  private final Supplier<DriverRegistry> drivers;

  record StartPreparation(
      Execution execution,
      LocalTurnPlan plan,
      Long cut,
      String summary,
      List<LocalTurnPlan.Input> history) {}

  LocalTurnWork(
      HarnessStore.Transaction tx,
      HarnessStore store,
      LocalExecutionStore local,
      LocalExecutionStore.Execution turn,
      ThreadState thread,
      List<ThreadCommand> queued,
      Supplier<DriverRegistry> drivers) {
    this.tx = tx;
    this.store = store;
    this.local = local;
    this.turn = turn;
    this.thread = thread;
    this.queued = queued;
    this.drivers = drivers;
    this.fact = tx.exits().find(turn.id()).orElse(null);
    this.data = (ObjectNode) JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, turn.journal());
  }

  StartPreparation startPreparation(LocalTurnPlan plan) {
    if (plan.compact()) {
      return new StartPreparation(execution(), plan, null, "", List.of());
    }
    var cut =
        LocalAgentDriver.runInputHead(
            tx.entries().loadPath(turn.launchEntryId()), turn.launchEntryId());
    if (tx.entries().find(cut).orElseThrow().payload() instanceof RootPayload) {
      return new StartPreparation(execution(), plan, null, "", List.of());
    }
    var path = tx.entries().loadPath(cut);
    var history =
        path.entries().stream()
            .map(Entry::payload)
            .filter(MessagePayload.class::isInstance)
            .map(MessagePayload.class::cast)
            .filter(message -> message.message().role() == AgentMessageRole.USER)
            .flatMap(message -> message.message().contents().stream())
            .map(LocalTurnPlan::input)
            .filter(Objects::nonNull)
            .filter(input -> input.type() != LocalTurnPlan.InputType.TEXT)
            .distinct()
            .toList();
    return new StartPreparation(
        execution(), plan, cut, LocalHistoryHandoff.summarize(path), history);
  }

  Execution execution() {
    var identity = identity();
    var placement = identity.placement();
    return new Execution(
        identity.controlId(),
        identity.actorId(),
        turn.sessionId(),
        ExecutionRootSession.resolve(tx, thread),
        thread.rootThreadId(),
        identity.spaceId(),
        placement.environmentId(),
        placement.cwd(),
        identity.agent().agentId());
  }

  LocalTurnPlan decodePlan() {
    try {
      return LocalAgentDriver.decodePlan(turn.plan());
    } catch (IllegalStateException oldOrMalformedPlan) {
      if (turn.terminalEntryId() == null && !stopped()) {
        data.put("incompatiblePlan", true);
        rejectAndWake("LOCAL_PLAN_INCOMPATIBLE");
      }
      return null;
    }
  }

  HistoryStartPayload launchAnchor() {
    return (HistoryStartPayload) tx.entries().find(turn.launchEntryId()).orElseThrow().payload();
  }

  TurnIdentity identity() {
    return launchAnchor().identity();
  }

  ThreadCommand steerCommand() {
    if (queued.isEmpty() || stopped() || turn.terminalEntryId() != null) {
      return null;
    }
    for (var command : queued) {
      String receipt = data.path("steerReceipts").path("steer:" + command.sequence()).asString();
      // 已确认送达的不等待回答或落史即可继续投递；明确留队的阻塞后续命令越序，留到下一回合边界处理。
      if ("DELIVERED".equals(receipt)) {
        continue;
      }
      if ("QUEUED".equals(receipt)) {
        return null;
      }
      return command.payload() instanceof UserMessageCommandPayload message
              && message.isAppend()
              && identity().controlId().equals(message.identity().controlId())
          ? command
          : null;
    }
    return null;
  }

  boolean pendingSteer(ThreadCommand command) {
    return data.path("pendingSteer").asString().equals("steer:" + command.sequence());
  }

  boolean canSteer(Route route, Snapshot snapshot) {
    var binding = local.binding(thread.id()).orElse(null);
    return binding != null
        && snapshot.state() == State.RUNNING
        && route.instance().equals(turn.daemonInstanceId())
        && binding.evidence().steer(data.path("sessionCapabilities"));
  }

  boolean stopped() {
    return thread.executionControl().isStopped()
        || data.path("stop").asBoolean()
        || fact != null && (fact.abandonedAt() != null || fact.accessRevokedAt() != null);
  }

  boolean needsAbort() {
    return stopped() || data.path("abortNative").asBoolean();
  }

  boolean canDeliverControl() {
    return fact != null
        && !fact.state().confirmed()
        && !needsAbort()
        && turn.terminalEntryId() == null;
  }

  /** 本轮已结束或停止，且执行已确认退出（或从未启动过进程）。 */
  boolean terminal() {
    return (turn.terminalEntryId() != null || stopped())
        && (fact == null || fact.state().confirmed());
  }

  LocalApprovalJournal approvals() {
    return new LocalApprovalJournal(data);
  }

  /** The YOLO switch of the execution root. */
  boolean yolo() {
    return tx.threads().find(thread.rootThreadId()).orElseThrow().yoloEnabled();
  }

  LocalAnswerJournal answers() {
    return new LocalAnswerJournal(data);
  }

  void save() {
    local.journal(turn.id(), data.toString());
  }

  void afterCommit(Runnable action) {
    store.afterCommit(action);
  }

  /** 拒绝回合并在同一事务唤醒线程：未登记执行的回合不会再有退出确认来推进排队输入与父级结算。 */
  void rejectAndWake(String code) {
    failRejected(code);
    save();
    tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
  }

  void failRejected(String code) {
    String safeCode = code == null || code.isBlank() ? "LOCAL_TURN_REJECTED" : code;
    String runtime =
        local.binding(thread.id()).map(LocalExecutionStore.Binding::runtime).orElse("unknown");
    terminateWithoutPlan(safeCode, "The Local turn was rejected: " + safeCode, runtime);
  }

  LocalStepCheckpoint checkpoint() {
    return LocalStepCheckpoint.fromJournal(
        data, turn.terminalStatus() != null, turn.nativeSessionId());
  }

  LocalStepProjector projector() {
    return new LocalStepProjector(decodePlan().runtime());
  }

  void writeProjection(LocalStepProjector.Projection projection) {
    writeProjection(projection, null);
  }

  void writeProjection(LocalStepProjector.Projection projection, String runtime) {
    if (!projection.actions().isEmpty()) {
      var result =
          new LocalHistoryWriter()
              .write(
                  tx,
                  turn,
                  thread,
                  projection.actions(),
                  request ->
                      queued.stream()
                          .filter(command -> request.equals("steer:" + command.sequence()))
                          .findFirst()
                          .orElseThrow(),
                  null,
                  TurnEndReason.USER_STOP,
                  runtime,
                  data);
      thread = result.thread();
      turn = local.find(turn.id()).orElseThrow();
    }
    var liveIds =
        projection.checkpoint().liveJobs().stream()
            .filter(job -> job.source() == JobSource.NATIVE)
            .map(job -> job.jobId())
            .collect(Collectors.toSet());
    if (data.has("jobStops")) {
      var stops = (ObjectNode) data.path("jobStops");
      for (String job : new ArrayList<>(stops.propertyNames())) {
        if (!liveIds.contains(job)) {
          stops.remove(job);
        }
      }
    }
    projection.checkpoint().writeTo(data);
    if (projection.checkpoint().ended()) {
      data.remove("jobStops");
      data.remove("jobStopAttempts");
      answers().closeQuestion();
      approvals().clear();
    }
  }

  void terminate(String code, String message) {
    terminateWithProjector(code, message, projector());
  }

  void terminateWithoutPlan(String code, String message, String runtime) {
    terminateWithProjector(code, message, new LocalStepProjector(runtime), runtime);
  }

  private void terminateWithProjector(String code, String message, LocalStepProjector projector) {
    terminateWithProjector(code, message, projector, null);
  }

  private void terminateWithProjector(
      String code, String message, LocalStepProjector projector, String runtime) {
    if (turn.terminalEntryId() != null || stopped()) {
      return;
    }
    writeProjection(
        projector.terminate(
            projector.includePendingInputs(
                checkpoint(), LocalStepProjector.pendingInputs(data, queued)),
            new LocalStepFrame.Outcome("failed", code, message)),
        runtime);
    answers().closeQuestion();
  }

  void exit(ExecutionExitState evidence) {
    var confirmation = ExecutionExitLedger.confirm(tx, fact, evidence, tx.now()).orElseThrow();
    if (!confirmation.changed()) {
      return;
    }
    var ended = local.find(turn.id()).orElseThrow();
    if (!stopped()
        && ended.terminalEntryId() != null
        && ended.nativeSessionId() != null
        && !ended.nativeSessionId().isBlank()
        && "SUCCEEDED".equals(ended.terminalStatus())
        && fact.abandonedAt() == null
        && evidence == ExecutionExitState.REMOTE_ACKNOWLEDGED) {
      var anchor = launchAnchor();
      local
          .binding(thread.id())
          .ifPresent(
              binding -> {
                if (anchor instanceof CompactionStartPayload) {
                  // Compact never sends a reminder; retain the previous injection hash.
                  if (binding.head() != null
                      && binding
                          .head()
                          .equals(
                              LocalAgentDriver.runInputHead(
                                  tx.entries().loadPath(turn.launchEntryId()),
                                  turn.launchEntryId()))
                      && ended.nativeSessionId().equals(binding.nativeSessionId())) {
                    local.bind(binding.advanceHead(ended.terminalEntryId()));
                  }
                } else {
                  local.bind(
                      binding.establishSession(ended.terminalEntryId(), ended.nativeSessionId()));
                }
              });
    }
    ExecutionExitLedger.advanceAfterConfirmation(tx, thread.id(), confirmation, drivers.get());
    if (!stopped()) {
      tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
    }
  }
}
