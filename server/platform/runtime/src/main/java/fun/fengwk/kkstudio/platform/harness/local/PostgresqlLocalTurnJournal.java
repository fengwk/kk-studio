package fun.fengwk.kkstudio.platform.harness.local;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Authorization;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Event;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.History;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.NoStart;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.PreparedPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Route;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.State;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.RealtimeEventSink;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/** Owns the short, fenced database transactions between LocalTurnWorker and the host journal. */
public final class PostgresqlLocalTurnJournal implements LocalTurnWorker.Journal {
  private static final Duration RECHECK = Duration.ofMillis(500);

  private final HarnessStore store;
  private final Supplier<DriverRegistry> drivers;
  private final UUID nodeId;
  private final LocalTurnEventWriter events;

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
        Long cut,
        String summary,
        List<LocalTurnPlan.Input> history);

    Prepared<Input> input(Execution execution, List<LocalTurnPlan.Input> inputs);

    /** Locks the original grant and returns whether its space is archived. */
    default boolean lockAuthorization(TurnIdentity identity, Long rootThreadId) {
      return false;
    }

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
    this.events = new LocalTurnEventWriter(Objects.requireNonNull(realtime));
    this.preparation = Objects.requireNonNull(preparation);
  }

  public static AgentDriver driver(
      HarnessStore store,
      UUID nodeId,
      RealtimeEventSink realtime,
      LocalTurnGateway gateway,
      Preparation preparation,
      Supplier<DriverRegistry> drivers,
      Supplier<ProcessorLeaseConfig> leaseConfig,
      ScheduledExecutorService scheduler,
      Executor heartbeatWorker) {
    return new LocalAgentDriver(
        new LocalTurnWorker(
            store,
            gateway,
            new PostgresqlLocalTurnJournal(store, nodeId, realtime, preparation, drivers),
            leaseConfig,
            scheduler,
            heartbeatWorker));
  }

  @Override
  public LocalTurnWorker.Launch prepare(ClaimedWork claim, Route route) {
    var pending =
        admit(
            claim,
            route,
            (work, blocked) -> {
              if (work.fact != null || work.stopped() || work.turn.terminalEntryId() != null) {
                return null;
              }
              if (blocked != null) {
                work.rejectAndWake(blocked);
                return null;
              }
              LocalTurnPlan plan = work.decodePlan();
              return plan == null ? null : work.startPreparation(plan);
            },
            CommitOptions.PREPARE_START);
    Prepared<PreparedPlan> prepared =
        pending == null
            ? null
            : preparation.prepare(
                pending.execution(),
                pending.plan(),
                pending.cut(),
                pending.summary(),
                pending.history());
    return admit(
        claim,
        route,
        (work, blocked) -> {
          var fact = work.fact;
          var turn = work.turn;
          if (fact != null && fact.state().confirmed()
              || fact == null && (work.stopped() || turn.terminalEntryId() != null)
              || work.decodePlan() == null) {
            return null;
          }
          UUID daemon = turn.daemonInstanceId();
          UUID generation = turn.routeGeneration();
          PreparedPlan launchPlan;
          if (fact == null) {
            if (blocked != null) {
              work.rejectAndWake(blocked);
              return null;
            }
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
            // Compaction runs no tools. A YOLO run starts without native approvals, so its tools
            // never wait for a server round trip; switching YOLO off applies from the next run.
            work.data.put(
                "hostApprovals",
                !launchPlan.plan().compact()
                    && !work.yolo()
                    && work.local.binding(work.thread.id()).orElseThrow().evidence().approvals());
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
                    ExecutionExitKind.LOCAL_EXECUTION,
                    null,
                    claim.requiredEnvironmentId(),
                    turn.launchEntryId());
          } else {
            if (work.stopped() && !work.data.path("offered").asBoolean() && !turn.accepted()) {
              work.exit(ExecutionExitState.NOT_STARTED);
              return null;
            }
            launchPlan =
                HarnessJson.STRICT_DECIMAL.treeToValue(
                    work.data.required("preparedPlan"), PreparedPlan.class);
          }
          var identity = work.identity();
          var placement = identity.placement();
          // ATTACH must repeat the original launch authorization after the turn is inactive.
          // Before offering START, lockAuthorization still checks the original placement and owner.
          Authorization authorization =
              new Authorization(
                  fact.executionId(),
                  identity.controlId(),
                  daemon,
                  generation,
                  fact.registeredAt().toEpochMilli(),
                  placement != null && identity.actorId().equals(placement.environmentOwnerId()));
          var pendingAnswer =
              work.answers().delivery(work.stopped() || turn.terminalEntryId() != null);
          return new LocalTurnWorker.Launch(
              authorization,
              launchPlan,
              turn.accepted(),
              work.data.path("offered").asBoolean(),
              turn.epoch() == null ? "" : turn.epoch(),
              turn.cursor(),
              work.needsAbort(),
              pendingAnswer,
              work.data.path("hostApprovals").asBoolean());
        },
        pending == null ? CommitOptions.DEFAULT : CommitOptions.PREPARE_START);
  }

  @Override
  public void beforeStart(ClaimedWork claim, Route route) {
    boolean offered =
        admit(
            claim,
            route,
            (work, blocked) -> {
              if (!work.canDeliverControl()
                  || work.turn.accepted()
                  || work.fact.state() != ExecutionExitState.UNCONFIRMED
                  || !work.turn.routeGeneration().equals(route.generation())
                  || work.data.path("offered").asBoolean()) {
                throw new ClaimLostSignal();
              }
              if (blocked != null) {
                work.rejectAndWake(blocked);
                work.exit(ExecutionExitState.NOT_STARTED);
                return false;
              }
              work.data.put("offered", true);
              work.save();
              return true;
            },
            CommitOptions.OFFER_CONTROL);
    if (!offered) {
      throw new ClaimLostSignal();
    }
  }

  @Override
  public void beforeControl(ClaimedWork claim, Route route, LocalTurnWorker.Answer answer) {
    if (answer == null) {
      commit(
          claim,
          route,
          work -> {
            if (work.fact == null || work.fact.state().confirmed() || !work.needsAbort()) {
              throw new ClaimLostSignal();
            }
            return null;
          });
      return;
    }
    boolean offered =
        admit(
            claim,
            route,
            (work, blocked) -> {
              if (!work.canDeliverControl()) {
                return false;
              }
              var answers = work.answers();
              boolean changed =
                  blocked == null ? answers.offer(answer) : answers.rejectPending(answer, blocked);
              if (changed) {
                work.save();
              }
              return blocked == null && changed;
            },
            CommitOptions.OFFER_CONTROL);
    if (!offered) {
      throw new ClaimLostSignal();
    }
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
                  "UNSUPPORTED_CAPABILITY",
                  "CAPACITY",
                  "AUTHORIZATION_EXPIRED",
                  "ADMISSION_PAUSED" -> {
                ended = work.turn.terminalEntryId() == null && !work.stopped();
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
            if (work.turn.terminalEntryId() == null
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
            work.save();
          } else if (ended) {
            work.save();
          }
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
  public LocalTurnWorker.Decision nextDecision(ClaimedWork claim, Route route) {
    if (commit(claim, route, PostgresqlLocalTurnJournal::pendingDecision) == null) {
      return null;
    }
    return admit(
        claim,
        route,
        (work, blocked) -> blocked == null ? pendingDecision(work) : null,
        CommitOptions.OFFER_CONTROL);
  }

  private static LocalTurnWorker.Decision pendingDecision(LocalTurnWork work) {
    return work.canDeliverControl() && !work.checkpoint().ended() ? work.approvals().next() : null;
  }

  @Override
  public boolean recordDecision(
      ClaimedWork claim, Route route, LocalTurnWorker.Decision decision, Snapshot reply) {
    return commit(
        claim,
        route,
        work -> {
          boolean settled = work.approvals().record(decision, reply);
          if (settled) {
            work.save();
          }
          return settled;
        });
  }

  @Override
  public LocalTurnWorker.JobStop reserveJobStop(ClaimedWork claim, Route route) {
    if (commit(claim, route, PostgresqlLocalTurnJournal::pendingJobStop) == null) {
      return null;
    }
    return admit(
        claim,
        route,
        (work, blocked) -> {
          String job = blocked == null ? pendingJobStop(work) : null;
          if (job == null) {
            return null;
          }
          // Commit uncertainty before host I/O: a crashed sender must never repeat a side effect.
          work.data.withObjectProperty("jobStops").put(job, "UNKNOWN");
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
        },
        CommitOptions.OFFER_CONTROL);
  }

  private static String pendingJobStop(LocalTurnWork work) {
    if (!work.canDeliverControl() || work.checkpoint().ended()) {
      return null;
    }
    for (var entry : work.data.path("jobStops").properties()) {
      if ("PENDING".equals(entry.getValue().asString())) {
        return entry.getKey();
      }
    }
    return null;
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
                  : JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, reply.receipt());
          String kind = receipt == null ? "" : receipt.path("kind").asString();
          boolean rejected =
              "rejected".equals(kind)
                  || "unsupported".equals(kind)
                  || "UNSUPPORTED_CAPABILITY".equals(reply.error())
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
        CommitOptions.QUEUE);
  }

  @Override
  public LocalTurnWorker.Steer reserveSteer(ClaimedWork claim, Route route, Snapshot snapshot) {
    // Receipt-only queries are reconciliation, not admission. Check the grant only for fresh input.
    var reservation =
        commit(claim, route, work -> steerReservation(work, route, snapshot), CommitOptions.QUEUE);
    if (reservation.reconciled() != null || reservation.fresh() == null) {
      return reservation.reconciled();
    }
    var candidate = reservation.fresh();
    if (!admit(
        claim,
        route,
        (work, blocked) -> blocked == null && isFreshSteer(work, route, snapshot, candidate),
        CommitOptions.STEER)) {
      return null;
    }
    Prepared<Input> prepared = preparation.input(candidate.execution(), candidate.parts());
    return admit(
        claim,
        route,
        (work, blocked) -> {
          if (blocked != null || !isFreshSteer(work, route, snapshot, candidate)) {
            return null;
          }
          var key = "steer:" + candidate.sequence();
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
          return new LocalTurnWorker.Steer(key, input, false);
        },
        CommitOptions.STEER);
  }

  private static boolean isFreshSteer(
      LocalTurnWork work, Route route, Snapshot snapshot, SteerPreparation candidate) {
    var command = work.steerCommand();
    return work.canDeliverControl()
        && !work.checkpoint().ended()
        && command != null
        && command.sequence() == candidate.sequence()
        && !work.pendingSteer(command)
        && work.canSteer(route, snapshot);
  }

  private SteerReservation steerReservation(LocalTurnWork work, Route route, Snapshot snapshot) {
    var checkpoint = work.checkpoint();
    if (!work.stopped() && work.turn.terminalEntryId() == null && !checkpoint.ended()) {
      String pending = work.data.path("pendingSteer").asString("");
      if (!pending.isEmpty()) {
        boolean confirmed = checkpoint.pendingInputs().contains(pending);
        boolean stillQueued =
            work.queued.stream().anyMatch(command -> pending.equals("steer:" + command.sequence()));
        if (confirmed || !stillQueued) {
          if (confirmed) {
            work.data.withObjectProperty("steerReceipts").put(pending, "DELIVERED");
          }
          work.data.remove("pendingSteer");
          work.data.remove("steerInput");
          work.save();
        } else {
          Input frozen =
              HarnessJson.STRICT_DECIMAL.treeToValue(work.data.required("steerInput"), Input.class);
          return new SteerReservation(new LocalTurnWorker.Steer(pending, frozen, true), null);
        }
      }
    }
    var command = work.steerCommand();
    if (!work.canDeliverControl()
        || checkpoint.ended()
        || command == null
        || work.pendingSteer(command)
        || !work.canSteer(route, snapshot)) {
      return new SteerReservation(null, null);
    }
    var message = (UserMessageCommandPayload) command.payload();
    var inputs = message.message().contents().stream().map(LocalTurnPlan::input).toList();
    return new SteerReservation(
        null,
        inputs.contains(null)
            ? null
            : new SteerPreparation(command.sequence(), work.execution(), inputs));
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
                  : JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, reply.receipt());
          String kind = receipt == null ? "" : receipt.path("kind").asString();
          String code = receipt == null ? "" : receipt.path("code").asString();
          boolean delivered = "accepted".equals(kind);
          boolean unsupported =
              "UNSUPPORTED_CAPABILITY".equals(reply.error())
                  || "unsupported".equals(kind)
                  || "rejected".equals(kind) && "unsupported".equals(code);
          boolean queued =
              unsupported
                  || !steer.offered()
                      && ("NOT_ACTIVE".equals(reply.error())
                          || "INVALID_INPUT".equals(reply.error())
                          || "CAPACITY".equals(reply.error()))
                  || "rejected".equals(kind)
                      && ("not_active".equals(code) || "no_active_turn".equals(code));
          // 结果未知保留冻结输入与 pendingSteer，后续仅以 receiptOnly 查原回执，绝不重新投递。
          if (delivered || queued) {
            work.data.remove("pendingSteer");
            work.data.remove("steerInput");
          }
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
        CommitOptions.QUEUE);
  }

  @Override
  public void commitEvents(ClaimedWork claim, Route route, List<Event> events) {
    commit(
        claim,
        route,
        work -> {
          this.events.apply(work, events);
          return null;
        },
        CommitOptions.QUEUE);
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
          CommitOptions.SELF_FENCED);
    } catch (ClaimLostSignal lost) {
      // No side effect after ownership changes.
    }
  }

  private <T> T commit(ClaimedWork claim, Route route, Function<LocalTurnWork, T> mutation) {
    return commit(claim, route, mutation, CommitOptions.DEFAULT);
  }

  private <T> T commit(
      ClaimedWork claim, Route route, Function<LocalTurnWork, T> mutation, CommitOptions options) {
    return commit(claim, route, (work, blocked) -> mutation.apply(work), options, null);
  }

  private <T> T admit(
      ClaimedWork claim,
      Route route,
      BiFunction<LocalTurnWork, String, T> mutation,
      CommitOptions options) {
    try {
      return commit(claim, route, mutation, options, null);
    } catch (GrantDenied denied) {
      // The authorization transaction may be rollback-only. A separate fenced transaction can
      // settle a rejection, but must never use the failed check to allow a delivery.
      return commit(
          claim, route, mutation, options.withoutAdmission(), "TURN_AUTHORIZATION_CHANGED");
    }
  }

  private <T> T commit(
      ClaimedWork claim,
      Route route,
      BiFunction<LocalTurnWork, String, T> mutation,
      CommitOptions options,
      String denied) {
    return store.transaction(
        tx -> {
          var local = tx.driverStorage(LocalAgentDriver.ID, LocalExecutionStore.class);
          var initial = local.find(claim.target().id()).orElseThrow(ClaimLostSignal::new);
          if (!initial.environmentId().equals(claim.requiredEnvironmentId().value())) {
            throw new ClaimLostSignal();
          }
          String blocked = denied;
          if (options.admission() != Admission.NONE
              && initial.terminalEntryId() == null
              && (options.admission() != Admission.PREPARE_START
                  || tx.exits().find(initial.id()).isEmpty())) {
            var owner = tx.threads().find(initial.threadId()).orElseThrow(ClaimLostSignal::new);
            var start =
                (HistoryStartPayload)
                    tx.entries().find(initial.launchEntryId()).orElseThrow().payload();
            try {
              if (preparation.lockAuthorization(start.identity(), owner.rootThreadId())) {
                blocked = "SPACE_ARCHIVED";
              }
            } catch (DomainException failure) {
              switch (failure.reason()) {
                case "RESOURCE_NOT_FOUND",
                    "TURN_AUTHORIZATION_CHANGED",
                    "TURN_PLACEMENT_CHANGED",
                    "ASSET_OWNER_CHANGED" -> throw new GrantDenied(failure);
                default -> throw failure;
              }
            }
          }
          ExecutionExitLedger.lockAncestorChain(tx, initial.threadId());
          // Daemon admission locks the environment before its connection row; take the connection
          // row after the authorization and ancestor-chain locks.
          if (route != null) {
            requireRoute(tx, route);
          }
          var thread = tx.threads().find(initial.threadId()).orElseThrow(ClaimLostSignal::new);
          var queue =
              options.lockQueue()
                  ? tx.commands().loadQueued(thread.id())
                  : List.<ThreadCommand>of();
          var turn = local.lock(initial.id()).orElseThrow(ClaimLostSignal::new);
          T result =
              mutation.apply(
                  new LocalTurnWork(tx, store, local, turn, thread, queue, drivers), blocked);
          if (options.finalFence()) {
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

  private enum Admission {
    NONE,
    PREPARE_START,
    CONTROL
  }

  private record CommitOptions(boolean finalFence, boolean lockQueue, Admission admission) {
    private static final CommitOptions DEFAULT = new CommitOptions(true, false, Admission.NONE);
    private static final CommitOptions QUEUE = new CommitOptions(true, true, Admission.NONE);
    private static final CommitOptions SELF_FENCED =
        new CommitOptions(false, false, Admission.NONE);
    private static final CommitOptions PREPARE_START =
        new CommitOptions(true, false, Admission.PREPARE_START);
    private static final CommitOptions OFFER_CONTROL =
        new CommitOptions(true, false, Admission.CONTROL);
    private static final CommitOptions STEER = new CommitOptions(true, true, Admission.CONTROL);

    private CommitOptions withoutAdmission() {
      return new CommitOptions(finalFence, lockQueue, Admission.NONE);
    }
  }

  private static final class GrantDenied extends RuntimeException {
    private GrantDenied(DomainException cause) {
      super(cause);
    }
  }

  private record SteerReservation(LocalTurnWorker.Steer reconciled, SteerPreparation fresh) {}

  private record SteerPreparation(
      long sequence, Execution execution, List<LocalTurnPlan.Input> parts) {}
}
