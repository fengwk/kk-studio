package fun.fengwk.kkstudio.platform.harness.local;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalHistoryHandoff;
import fun.fengwk.kkstudio.harness.local.LocalHistoryWriter;
import fun.fengwk.kkstudio.harness.local.LocalRuntimeEvidence;
import fun.fengwk.kkstudio.harness.local.LocalStepAction;
import fun.fengwk.kkstudio.harness.local.LocalStepCheckpoint;
import fun.fengwk.kkstudio.harness.local.LocalStepFrame;
import fun.fengwk.kkstudio.harness.local.LocalStepProjector;
import fun.fengwk.kkstudio.harness.local.LocalStepProtocol;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Authorization;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Event;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.EventKind;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.History;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.NoStart;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.PreparedPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Route;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.State;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore.Turn;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.RealtimeEventSink;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Owns the short, fenced database transactions between LocalTurnWorker and the host journal. */
@Slf4j
public final class PostgresqlLocalTurnJournal implements LocalTurnWorker.Journal {
  private static final Duration RECHECK = Duration.ofMillis(500);

  private final HarnessStore store;
  private final Supplier<DriverRegistry> drivers;
  private final UUID nodeId;
  private final RealtimeEventSink realtime;

  private final Preparation preparation;

  /**
   * Also carries the sources of dependencies actually included, for the final authorization check.
   */
  public record Prepared<T>(T value, List<LocalTurnPlan.Input> sources) {}

  public interface Preparation {
    /** Returns null when the host definitively rejected a required history handoff. */
    Prepared<PreparedPlan> prepare(
        Execution execution,
        LocalTurnPlan plan,
        UUID cut,
        String summary,
        List<LocalTurnPlan.Input> history);

    Prepared<Input> input(Execution execution, List<LocalTurnPlan.Input> inputs);

    default void lockAuthorization(TurnIdentity identity, UUID rootThreadId) {}

    default boolean authorizedReferences(Execution execution, List<LocalTurnPlan.Input> inputs) {
      return true;
    }
  }

  public PostgresqlLocalTurnJournal(
      HarnessStore store,
      UUID nodeId,
      RealtimeEventSink realtime,
      Preparation preparation,
      Supplier<DriverRegistry> drivers) {
    this.drivers = Objects.requireNonNull(drivers);
    this.store = Objects.requireNonNull(store);
    this.nodeId = Objects.requireNonNull(nodeId);
    this.realtime = Objects.requireNonNull(realtime);
    this.preparation = Objects.requireNonNull(preparation);
  }

  public static AgentDriver driver(
      HarnessStore store,
      UUID nodeId,
      RealtimeEventSink realtime,
      LocalTurnGateway gateway,
      Preparation preparation,
      Supplier<DriverRegistry> drivers) {
    return new LocalAgentDriver(
        new LocalTurnWorker(
            gateway,
            new PostgresqlLocalTurnJournal(store, nodeId, realtime, preparation, drivers)));
  }

  @Override
  public LocalTurnWorker.Launch prepare(ClaimedWork claim, Route route) {
    var pending =
        commit(
            claim,
            route,
            work -> {
              if (work.fact != null || work.stopped() || work.turn.endEntryId() != null) {
                return null;
              }
              LocalTurnPlan plan = work.decodePlan();
              return plan == null ? null : work.startPreparation(plan);
            },
            true,
            false,
            true);
    Prepared<PreparedPlan> prepared =
        pending == null
            ? null
            : preparation.prepare(
                pending.execution(),
                pending.plan(),
                pending.cut(),
                pending.summary(),
                pending.history());
    return commit(
        claim,
        route,
        work -> {
          var fact = work.fact;
          var turn = work.turn;
          if (fact != null && fact.state().confirmed()
              || fact == null && (work.stopped() || turn.endEntryId() != null)
              || work.decodePlan() == null) {
            return null;
          }
          UUID daemon = turn.daemonInstanceId();
          UUID generation = turn.routeGeneration();
          PreparedPlan launchPlan;
          if (fact == null) {
            if (prepared == null) {
              work.rejectAndWake("LOCAL_HANDOFF_UNAVAILABLE");
              return null;
            }
            if (!preparation.authorizedReferences(pending.execution(), prepared.sources())) {
              work.rejectAndWake("LOCAL_INPUT_AUTHORIZATION_CHANGED");
              return null;
            }
            launchPlan = prepared.value();
            work.data.set("preparedPlan", HarnessJson.STRICT_DECIMAL.valueToTree(launchPlan));
            work.save();
            daemon = route.instance();
            generation = route.generation();
            work.local.authorize(turn.id(), daemon, generation);
            fact =
                ExecutionExitLedger.register(
                    work.tx,
                    turn.id(),
                    turn.threadId(),
                    turn.id(),
                    1,
                    claim.leaseToken(),
                    ExecutionExitKind.LOCAL_TURN,
                    null,
                    claim.requiredEnvironmentId(),
                    turn.startEntryId());
          } else {
            if (work.stopped() && !work.data.path("offered").asBoolean() && !turn.accepted()) {
              work.exit(ExecutionExitState.NOT_STARTED);
              return null;
            }
            launchPlan =
                HarnessJson.STRICT_DECIMAL.treeToValue(
                    work.data.required("preparedPlan"), PreparedPlan.class);
          }
          Authorization authorization =
              new Authorization(
                  fact.executionId(),
                  work.identity().turnId(),
                  daemon,
                  generation,
                  fact.registeredAt().toEpochMilli());
          var pendingAnswer = work.answers().delivery(work.stopped() || turn.endEntryId() != null);
          return new LocalTurnWorker.Launch(
              authorization,
              launchPlan,
              turn.accepted(),
              work.data.path("offered").asBoolean(),
              turn.epoch() == null ? "" : turn.epoch(),
              turn.cursor(),
              work.stopped()
                  || work.data.path("abortNative").asBoolean()
                  || fact.abandonedAt() != null,
              pendingAnswer);
        },
        true,
        false,
        pending != null);
  }

  @Override
  public void beforeStart(ClaimedWork claim, Route route) {
    commit(
        claim,
        route,
        work -> {
          if (work.stopped()
              || work.turn.accepted()
              || work.turn.endEntryId() != null
              || work.fact == null
              || work.fact.state() != ExecutionExitState.UNCONFIRMED
              || !work.turn.routeGeneration().equals(route.generation())
              || work.data.path("offered").asBoolean()) {
            throw new ClaimLostSignal();
          }
          work.data.put("offered", true);
          work.save();
          return null;
        });
  }

  @Override
  public void beforeControl(ClaimedWork claim, Route route, LocalTurnWorker.Answer answer) {
    commit(
        claim,
        route,
        work -> {
          if (work.fact.state().confirmed()
              || answer != null
                  && (work.stopped()
                      || work.turn.endEntryId() != null
                      || !work.answers().offer(answer))) {
            throw new ClaimLostSignal();
          }
          if (answer != null) {
            work.save();
          }
          return null;
        });
  }

  @Override
  public boolean observe(ClaimedWork claim, Route route, Snapshot snapshot) {
    return commit(
        claim,
        route,
        work -> {
          String error = snapshot.error();
          if (snapshot.noStart() != NoStart.UNSPECIFIED) {
            var proof = snapshot.noStart();
            if (work.fact != null
                && !work.fact.state().confirmed()
                && (proof == NoStart.PRE_PROCESS_FAILURE
                    || !work.turn.accepted() && work.turn.epoch() == null)) {
              work.failRejected(
                  !empty(error)
                      ? error
                      : switch (proof) {
                        case SEALED -> "LOCAL_START_SEALED";
                        case PRE_PROCESS_FAILURE -> "LOCAL_PRE_PROCESS_FAILURE";
                        default -> "LOCAL_TURN_REJECTED";
                      });
              work.save();
              work.exit(ExecutionExitState.NOT_STARTED);
              return true;
            }
            return false;
          }
          boolean ended = false;
          if (!empty(error)) {
            switch (error) {
              case "PLAN_CONFLICT",
                  "IDENTITY_CONFLICT",
                  "INVALID_REQUEST",
                  "INVALID_AUTHORIZATION",
                  "INVALID_PLAN",
                  "INVALID_OPERATIONS",
                  "UNSUPPORTED_CAPABILITY",
                  "CAPACITY",
                  "AUTHORIZATION_EXPIRED",
                  "ADMISSION_PAUSED" -> {
                ended = work.turn.endEntryId() == null && !work.stopped();
                work.failRejected(error);
                work.save();
              }
              default -> {}
            }
            if (!"INVALID_CURSOR".equals(error) && !"PLAN_CONFLICT".equals(error)) {
              return ended;
            }
          }
          State state = snapshot.state();
          if (state == State.NOT_STARTED
              && !work.data.path("offered").asBoolean()
              && !work.turn.accepted()
              && !work.stopped()) {
            return false;
          }
          boolean accepted = false;
          if (state == State.ACCEPTED
              || state == State.RUNNING
              || !empty(snapshot.epoch())
              || snapshot.terminal() != null
              || snapshot.exited()) {
            if (!work.turn.accepted()) {
              work.local.accept(work.turn.id());
              accepted = true;
            }
          }
          boolean replayable =
              empty(error)
                  && snapshot.history() == History.COMPLETE
                  && !empty(snapshot.epoch())
                  && (work.turn.epoch() == null || work.turn.epoch().equals(snapshot.epoch()))
                  && snapshot.lastCursor() > work.turn.cursor();
          boolean exited = false;
          if (!replayable && (snapshot.terminal() != null || snapshot.exited())) {
            if (work.turn.endEntryId() == null
                && !work.stopped()
                && !"PLAN_CONFLICT".equals(error)) {
              ended = true;
              work.terminate("HISTORY_GAP", "Local event history is unavailable.");
            }
            if (snapshot.exited() && work.fact != null && !work.fact.state().confirmed()) {
              work.exit(ExecutionExitState.REMOTE_ACKNOWLEDGED);
              exited = true;
            }
          }
          var answers = work.answers();
          if (snapshot.live()
              && empty(error)
              && work.turn.epoch() != null
              && work.turn.epoch().equals(snapshot.epoch())
              && !replayable
              && !work.data.path("question").isMissingNode()
              && !work.data
                  .path("question")
                  .path("requestId")
                  .asString()
                  .equals(snapshot.question())
              && LocalAnswerJournal.status(answers.current())
                  != LocalAnswerReceiptDTO.Status.UNKNOWN) {
            answers.closeQuestion();
          }
          work.save();
          return accepted || ended || exited;
        });
  }

  @Override
  public boolean recordAnswer(
      ClaimedWork claim, Route route, LocalTurnWorker.Answer answer, Snapshot reply) {
    return commit(
        claim,
        route,
        work -> {
          boolean changed = work.answers().record(answer, reply);
          if (changed) {
            work.save();
          }
          return changed;
        });
  }

  @Override
  public LocalTurnWorker.JobStop reserveJobStop(ClaimedWork claim, Route route) {
    return commit(
        claim,
        route,
        work -> {
          if (work.stopped() || work.checkpoint().ended()) {
            return null;
          }
          var stops = work.data.withObjectProperty("jobStops");
          for (String job : stops.propertyNames()) {
            if ("PENDING".equals(stops.path(job).asString())) {
              // Commit uncertainty before host I/O: a crashed sender must never repeat a side
              // effect.
              stops.put(job, "UNKNOWN");
              var attempts = work.data.withObjectProperty("jobStopAttempts");
              int attempt = attempts.path(job).asInt(0) + 1;
              attempts.put(job, attempt);
              work.save();
              String request =
                  UUID.nameUUIDFromBytes(
                          (work.turn.id() + ":job-stop:" + job + ":" + attempt)
                              .getBytes(StandardCharsets.UTF_8))
                      .toString();
              return new LocalTurnWorker.JobStop(job, request);
            }
          }
          return null;
        },
        true,
        true);
  }

  @Override
  public void recordJobStop(
      ClaimedWork claim, Route route, LocalTurnWorker.JobStop stop, Snapshot reply) {
    commit(
        claim,
        route,
        work -> {
          if (work.stopped() || work.checkpoint().ended()) {
            return false;
          }
          var stops = work.data.withObjectProperty("jobStops");
          if (!stops.has(stop.jobId())) {
            return false;
          }
          var receipt =
              reply.receipt().isEmpty()
                  ? null
                  : HarnessJson.STRICT_DECIMAL.readTree(reply.receipt());
          String kind = receipt == null ? "" : receipt.path("kind").asString();
          boolean rejected =
              "rejected".equals(kind)
                  || "unsupported".equals(kind)
                  || "UNSUPPORTED_CAPABILITY".equals(reply.error())
                  || "NOT_FOUND".equals(reply.error())
                  || "NOT_ACTIVE".equals(reply.error());
          if (rejected) {
            stops.remove(stop.jobId());
            work.thread = work.thread.touchVersion(work.tx.now());
            work.tx.threads().update(work.thread);
          } else {
            stops.put(stop.jobId(), "accepted".equals(kind) ? "SENT" : "UNKNOWN");
          }
          work.save();
          return true;
        },
        true,
        true);
  }

  @Override
  public LocalTurnWorker.Steer reserveSteer(ClaimedWork claim, Route route, Snapshot snapshot) {
    var candidate =
        commit(
            claim,
            route,
            work -> {
              var command = work.steerCommand();
              if (command == null
                  || work.pendingSteer(command)
                  || !work.canSteer(route, snapshot)) {
                return null;
              }
              var message = (UserMessageCommandPayload) command.payload();
              var inputs = message.message().contents().stream().map(LocalTurnPlan::input).toList();
              return inputs.contains(null)
                  ? null
                  : new SteerPreparation(command.sequence(), work.execution(), inputs);
            },
            true,
            true,
            snapshot.state() == State.RUNNING);
    Prepared<Input> prepared =
        candidate == null ? null : preparation.input(candidate.execution(), candidate.parts());
    return commit(
        claim,
        route,
        work -> {
          var command = work.steerCommand();
          if (command == null) {
            return null;
          }
          var key = "steer:" + command.sequence();
          if (work.pendingSteer(command)) {
            Input frozen =
                HarnessJson.STRICT_DECIMAL.treeToValue(
                    work.data.required("steerInput"), Input.class);
            return new LocalTurnWorker.Steer(command.sequence(), key, frozen, true);
          }
          if (candidate == null
              || command.sequence() != candidate.sequence()
              || !work.canSteer(route, snapshot)) {
            return null;
          }
          Input input = prepared.value();
          if (!preparation.authorizedReferences(candidate.execution(), prepared.sources())
              || input.text().getBytes(StandardCharsets.UTF_8).length > 16 * 1024) {
            work.data.withObjectProperty("steerReceipts").put(key, "QUEUED");
            work.save();
            return null;
          }
          work.data.put("pendingSteer", key);
          work.data.set("steerInput", HarnessJson.STRICT_DECIMAL.valueToTree(input));
          work.save();
          return new LocalTurnWorker.Steer(command.sequence(), key, input, false);
        },
        true,
        true,
        candidate != null);
  }

  @Override
  public boolean recordSteer(
      ClaimedWork claim, Route route, LocalTurnWorker.Steer steer, Snapshot reply) {
    return commit(
        claim,
        route,
        work -> {
          if (work.stopped()
              || !steer.requestId().equals(work.data.path("pendingSteer").asString())) {
            return false;
          }
          var receipt =
              reply.receipt().isEmpty()
                  ? null
                  : HarnessJson.STRICT_DECIMAL.readTree(reply.receipt());
          String kind = receipt == null ? "" : receipt.path("kind").asString();
          String code = receipt == null ? "" : receipt.path("code").asString();
          boolean delivered = "accepted".equals(kind);
          boolean unsupported =
              "UNSUPPORTED_CAPABILITY".equals(reply.error())
                  || "unsupported".equals(kind)
                  || "rejected".equals(kind) && "unsupported".equals(code);
          boolean queued =
              unsupported
                  || "NOT_ACTIVE".equals(reply.error())
                  || "INVALID_INPUT".equals(reply.error())
                  || "CAPACITY".equals(reply.error())
                  || "rejected".equals(kind)
                      && ("not_active".equals(code) || "no_active_turn".equals(code));
          work.data.remove("pendingSteer");
          work.data.remove("steerInput");
          work.data
              .withObjectProperty("steerReceipts")
              .put(
                  steer.requestId(),
                  delivered ? "DELIVERED" : queued ? "QUEUED" : "DELIVERY_UNKNOWN");
          if (unsupported) {
            work.data.withObjectProperty("sessionCapabilities").put("steer", false);
          }
          work.save();
          return delivered || queued;
        },
        true,
        true);
  }

  @Override
  public void commitEvents(ClaimedWork claim, Route route, List<Event> events) {
    commit(
        claim,
        route,
        work -> {
          var actions = new ArrayList<LocalStepAction>();
          var checkpoint = work.checkpoint();
          var projector = work.projector();
          var deltas = new ArrayList<ProviderStreamEvent>();
          boolean exited = false;
          boolean changed = false;
          boolean adjacentDelta = false;
          String nativeId = null;
          Event last = null;
          long cursor = work.turn.cursor();
          for (Event event : List.copyOf(events)) {
            if (!work.turn.id().equals(event.turnId())
                || event.cursor() != ++cursor
                || work.turn.epoch() != null && !work.turn.epoch().equals(event.epoch())) {
              throw new IllegalArgumentException("Unexpected local run event coordinate");
            }
            last = event;
            if (!work.stopped() && !checkpoint.ended()) {
              LocalStepProjector.Projection projection = null;
              if (event.kind() == EventKind.EXIT && event.exited()) {
                projection =
                    projector.terminate(
                        projector.includePendingInputs(checkpoint, pendingInputs(work, actions)),
                        new LocalStepFrame.Outcome(
                            "failed",
                            "RUNTIME_EXITED",
                            "The native process exited without an ended frame."));
              } else if (event.kind() == EventKind.RECORD || event.kind() == EventKind.TERMINAL) {
                try {
                  var frame = LocalStepProtocol.decode(event.json());
                  if (frame instanceof LocalStepFrame.Ended) {
                    var pending = pendingInputs(work, actions);
                    checkpoint = projector.includePendingInputs(checkpoint, pending);
                  }
                  projection = projector.apply(checkpoint, frame);
                  if (frame instanceof LocalStepFrame.Session session) {
                    nativeId = session.nativeSessionId();
                    work.data.set(
                        "sessionCapabilities",
                        HarnessJson.STRICT_DECIMAL.valueToTree(session.capabilities()));
                  } else if (frame instanceof LocalStepFrame.Question) {
                    work.answers().closeQuestion();
                    work.data.set("question", HarnessJson.STRICT_DECIMAL.readTree(event.json()));
                    work.data.put("questionInteractionId", work.tx.nextId().toString());
                    work.data.put("questionCreatedAt", work.tx.now().toEpochMilli());
                  }
                  if (frame instanceof LocalStepFrame.Text text) {
                    appendDelta(
                        deltas, new ProviderStreamEvent.TextDelta(text.text()), adjacentDelta);
                  } else if (frame instanceof LocalStepFrame.Thinking thinking) {
                    appendDelta(
                        deltas,
                        new ProviderStreamEvent.ThinkingDelta(thinking.text()),
                        adjacentDelta);
                  }
                  adjacentDelta =
                      frame instanceof LocalStepFrame.Text
                          || frame instanceof LocalStepFrame.Thinking;
                  changed |=
                      !(frame instanceof LocalStepFrame.Text)
                          && !(frame instanceof LocalStepFrame.Thinking);
                } catch (LocalStepProtocol.ProtocolException invalid) {
                  projection =
                      projector.terminate(
                          projector.includePendingInputs(checkpoint, pendingInputs(work, actions)),
                          new LocalStepFrame.Outcome(
                              "failed", "LOCAL_PROTOCOL_ERROR", "Invalid local runtime protocol."));
                  work.data.put("abortNative", true);
                }
              }
              if (projection != null) {
                checkpoint = projection.checkpoint();
                actions.addAll(projection.actions());
              }
            }
            exited |= event.kind() == EventKind.EXIT && event.exited();
          }
          UUID oldHead = work.thread.headEntryId();
          work.writeProjection(new LocalStepProjector.Projection(checkpoint, actions));
          if (changed && oldHead.equals(work.thread.headEntryId())) {
            work.thread = work.thread.touchVersion(work.tx.now());
            work.tx.threads().update(work.thread);
          }
          if (last != null) {
            work.local.advanceBatch(
                work.turn.id(), last.epoch(), work.turn.cursor(), last.cursor(), nativeId);
          }
          work.turn = work.local.find(work.turn.id()).orElseThrow();
          publish(work, deltas);
          work.save();
          if (exited) {
            work.exit(ExecutionExitState.REMOTE_ACKNOWLEDGED);
          }
          return null;
        },
        true,
        true);
  }

  private static Map<String, String> pendingInputs(Work work, List<LocalStepAction> actions) {
    var pending = new LinkedHashMap<>(LocalStepProjector.pendingInputs(work.data, work.queued));
    for (var action : actions) {
      if (action instanceof LocalStepAction.OpenStep open
          && open.opening() instanceof LocalStepAction.Opening.SteerInputs steer) {
        steer.requestIds().forEach(pending::remove);
      }
    }
    return pending;
  }

  private static void appendDelta(
      List<ProviderStreamEvent> deltas, ProviderStreamEvent delta, boolean adjacent) {
    if (adjacent && !deltas.isEmpty()) {
      var previous = deltas.getLast();
      if (previous instanceof ProviderStreamEvent.TextDelta a
          && delta instanceof ProviderStreamEvent.TextDelta b) {
        deltas.set(deltas.size() - 1, new ProviderStreamEvent.TextDelta(a.text() + b.text()));
        return;
      }
      if (previous instanceof ProviderStreamEvent.ThinkingDelta a
          && delta instanceof ProviderStreamEvent.ThinkingDelta b) {
        deltas.set(deltas.size() - 1, new ProviderStreamEvent.ThinkingDelta(a.text() + b.text()));
        return;
      }
    }
    deltas.add(delta);
  }

  private void publish(Work work, List<ProviderStreamEvent> deltas) {
    if (deltas.isEmpty()) {
      return;
    }
    var events = new ArrayList<RealtimeEvent>();
    long sequence = work.data.path("outputSequence").asLong(0);
    for (var delta : deltas) {
      events.add(
          new RealtimeEvent.ModelDelta(
              work.thread.id(), work.turn.id(), 1, ++sequence, delta, work.tx.now()));
    }
    events.add(
        new RealtimeEvent.ModelCheckpoint(
            work.thread.id(), work.turn.id(), 1, sequence, work.tx.now()));
    work.data.put("outputSequence", sequence);
    var runId = work.turn.id();
    // 实时推送只加速显示，失败不影响已提交的事件与 ACK。
    store.afterCommit(
        () -> {
          try {
            realtime.appendAll(List.copyOf(events));
          } catch (RuntimeException failure) {
            log.warn("Failed to publish Local turn output for {}", runId, failure);
          }
        });
  }

  @Override
  public void yield(ClaimedWork claim, boolean progressed, boolean healthy) {
    try {
      commit(
          claim,
          null,
          work -> {
            if (work.terminal()) {
              fence(work.tx, claim);
              work.tx.work().delete(new WorkTarget(LocalTurnWorker.TYPE, work.turn.id()));
              work.local.delete(work.turn.id());
              return null;
            }
            if (work.data.path("incompatiblePlan").asBoolean()) {
              fence(work.tx, claim);
              work.tx.work().complete(claim);
              return null;
            }
            int previous = work.data.path("rechecksWithoutEvidence").asInt(0);
            int misses = progressed || healthy ? 0 : Math.min(6, previous + 1);
            if (misses != previous) {
              work.data.put("rechecksWithoutEvidence", misses);
              work.save();
            }
            fence(work.tx, claim);
            work.tx
                .work()
                .reschedule(
                    claim, Duration.ofMillis(Math.min(30_000L, RECHECK.toMillis() << misses)));
            return null;
          },
          false);
    } catch (ClaimLostSignal lost) {
      // No side effect after ownership changes.
    }
  }

  private <T> T commit(ClaimedWork claim, Route route, Function<Work, T> mutation) {
    return commit(claim, route, mutation, true);
  }

  private <T> T commit(
      ClaimedWork claim, Route route, Function<Work, T> mutation, boolean finalFence) {
    return commit(claim, route, mutation, finalFence, false);
  }

  private <T> T commit(
      ClaimedWork claim,
      Route route,
      Function<Work, T> mutation,
      boolean finalFence,
      boolean lockQueue) {
    return commit(claim, route, mutation, finalFence, lockQueue, false);
  }

  private <T> T commit(
      ClaimedWork claim,
      Route route,
      Function<Work, T> mutation,
      boolean finalFence,
      boolean lockQueue,
      boolean lockAuthorization) {
    return store.transaction(
        tx -> {
          if (route != null) {
            requireRoute(tx, route);
          }
          var local = tx.driverStorage(LocalAgentDriver.ID, LocalTurnStore.class);
          var initial = local.find(claim.target().id()).orElseThrow(ClaimLostSignal::new);
          if (!initial.environmentId().equals(claim.requiredEnvironmentId().value())) {
            throw new ClaimLostSignal();
          }
          if (lockAuthorization
              && initial.endEntryId() == null
              && (lockQueue || tx.exits().find(initial.id()).isEmpty())) {
            var owner = tx.threads().find(initial.threadId()).orElseThrow(ClaimLostSignal::new);
            var start =
                (TurnStartPayload)
                    tx.entries().find(initial.startEntryId()).orElseThrow().payload();
            preparation.lockAuthorization(start.identity(), owner.rootThreadId());
          }
          ExecutionExitLedger.lockAncestorChain(tx, initial.threadId());
          var thread = tx.threads().find(initial.threadId()).orElseThrow(ClaimLostSignal::new);
          var queue = lockQueue ? tx.commands().loadQueued(thread.id()) : List.<ThreadCommand>of();
          var turn = local.lock(initial.id()).orElseThrow(ClaimLostSignal::new);
          T result = mutation.apply(new Work(tx, local, turn, thread, queue));
          if (finalFence) {
            fence(tx, claim);
          }
          return result;
        });
  }

  private void requireRoute(HarnessStore.Transaction tx, Route route) {
    var local = tx.driverStorage(LocalAgentDriver.ID, PostgresqlLocalTurnStorage.class);
    if (!local.requireCurrentRoute(
        route.environmentId(), nodeId, route.instance(), route.generation())) {
      throw new ClaimLostSignal();
    }
  }

  private static void fence(HarnessStore.Transaction tx, ClaimedWork claim) {
    if (tx.work().lockClaimed(claim).isEmpty()) {
      throw new ClaimLostSignal();
    }
  }

  private static boolean empty(String value) {
    return value == null || value.isEmpty();
  }

  private record StartPreparation(
      Execution execution,
      LocalTurnPlan plan,
      UUID cut,
      String summary,
      List<LocalTurnPlan.Input> history) {}

  private record SteerPreparation(
      long sequence, Execution execution, List<LocalTurnPlan.Input> parts) {}

  private final class Work {
    final HarnessStore.Transaction tx;
    final LocalTurnStore local;
    Turn turn;
    ThreadState thread;
    final ExecutionExitFact fact;
    final ObjectNode data;
    final List<ThreadCommand> queued;

    Work(
        HarnessStore.Transaction tx,
        LocalTurnStore local,
        Turn turn,
        ThreadState thread,
        List<ThreadCommand> queued) {
      this.tx = tx;
      this.local = local;
      this.turn = turn;
      this.thread = thread;
      this.queued = queued;
      this.fact = tx.exits().find(turn.id()).orElse(null);
      this.data = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(turn.journal());
    }

    StartPreparation startPreparation(LocalTurnPlan plan) {
      if (plan.compact()) {
        return new StartPreparation(execution(), plan, null, "", List.of());
      }
      var cut =
          LocalAgentDriver.runInputHead(
              tx.entries().loadPath(turn.startEntryId()), turn.startEntryId());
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
          identity.turnId(),
          identity.actorId(),
          turn.sessionId(),
          thread.rootThreadId(),
          HarnessTurnAuthorization.authorizedSpace(identity.authorizationSource()),
          placement.environmentId(),
          placement.cwd());
    }

    LocalTurnPlan decodePlan() {
      try {
        return LocalAgentDriver.decodePlan(turn.plan());
      } catch (IllegalStateException oldOrMalformedPlan) {
        if (turn.endEntryId() == null && !stopped()) {
          data.put("incompatiblePlan", true);
          rejectAndWake("LOCAL_PLAN_INCOMPATIBLE");
        }
        return null;
      }
    }

    TurnStartPayload start() {
      return (TurnStartPayload) tx.entries().find(turn.startEntryId()).orElseThrow().payload();
    }

    TurnIdentity identity() {
      return start().identity();
    }

    ThreadCommand steerCommand() {
      if (queued.isEmpty() || stopped() || turn.endEntryId() != null) {
        return null;
      }
      for (var command : queued) {
        if (data.path("steerReceipts").has("steer:" + command.sequence())) {
          continue;
        }
        return command.payload() instanceof UserMessageCommandPayload message
                && identity().turnId().equals(message.appendToTurnId())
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
          && LocalRuntimeEvidence.from(binding).steer(data.path("sessionCapabilities"));
    }

    boolean stopped() {
      return thread.executionControl().isStopped()
          || data.path("stop").asBoolean()
          || fact != null && (fact.abandonedAt() != null || fact.accessRevokedAt() != null);
    }

    /** 本轮已结束或停止，且执行已确认退出（或从未启动过进程）。 */
    boolean terminal() {
      return (turn.endEntryId() != null || stopped()) && (fact == null || fact.state().confirmed());
    }

    LocalAnswerJournal answers() {
      return new LocalAnswerJournal(data);
    }

    void save() {
      local.journal(turn.id(), data.toString());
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
          local.binding(thread.id()).map(LocalTurnStore.Binding::runtime).orElse("unknown");
      terminateWithoutPlan(safeCode, "The Local turn was rejected: " + safeCode, runtime);
    }

    LocalStepCheckpoint checkpoint() {
      return data.has("checkpoint")
          ? LocalStepCheckpoint.fromJson(data.path("checkpoint").asString())
          : LocalStepCheckpoint.initial();
    }

    LocalStepProjector projector() {
      return new LocalStepProjector(turn.id(), decodePlan().runtime());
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
                    runtime);
        thread = result.thread();
        turn = local.find(turn.id()).orElseThrow();
      }
      var liveIds =
          projection.checkpoint().liveJobs().stream()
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
      data.put("checkpoint", projection.checkpoint().toJson());
      data.put("waiting", projection.checkpoint().waiting());
      if (projection.checkpoint().ended()) {
        data.remove("jobStops");
        data.remove("jobStopAttempts");
        answers().closeQuestion();
      }
    }

    void terminate(String code, String message) {
      terminateWithProjector(code, message, projector());
    }

    void terminateWithoutPlan(String code, String message, String runtime) {
      terminateWithProjector(code, message, new LocalStepProjector(turn.id(), runtime), runtime);
    }

    private void terminateWithProjector(String code, String message, LocalStepProjector projector) {
      terminateWithProjector(code, message, projector, null);
    }

    private void terminateWithProjector(
        String code, String message, LocalStepProjector projector, String runtime) {
      if (turn.endEntryId() != null || stopped()) {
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
          && ended.endEntryId() != null
          && ended.nativeSessionId() != null
          && !ended.nativeSessionId().isBlank()
          && "SUCCEEDED".equals(ended.terminalStatus())
          && fact.abandonedAt() == null
          && evidence == ExecutionExitState.REMOTE_ACKNOWLEDGED) {
        var start = start();
        local
            .binding(thread.id())
            .ifPresent(
                binding -> {
                  if (start.reason() == TurnStartReason.COMPACTION) {
                    // Compact never sends a reminder; retain the previous injection hash.
                    if (binding.head() != null
                        && binding
                            .head()
                            .equals(
                                LocalAgentDriver.runInputHead(
                                    tx.entries().loadPath(turn.startEntryId()),
                                    turn.startEntryId()))
                        && ended.nativeSessionId().equals(binding.nativeSessionId())) {
                      local.bind(binding.advanceHead(ended.lastStepEntryId()));
                    }
                  } else {
                    local.bind(
                        binding.establishSession(ended.lastStepEntryId(), ended.nativeSessionId()));
                  }
                });
      }
      ExecutionExitLedger.advanceAfterConfirmation(tx, thread.id(), confirmation, drivers.get());
      if (!stopped()) {
        tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
      }
    }
  }
}
