package fun.fengwk.kkstudio.platform.harness.local;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalHistoryHandoff;
import fun.fengwk.kkstudio.harness.local.LocalTurnProjection;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore.Turn;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.RealtimeEventSink;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClients;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalLaunchAuthorization;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnHistory;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnState;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Owns the short, fenced database transactions between LocalTurnWorker and the host journal. */
@Slf4j
public final class PostgresqlLocalTurnJournal implements LocalTurnWorker.Journal {
  private static final Duration RECHECK = Duration.ofMillis(500);
  private static final String GAP = "{\"type\":\"error\",\"code\":\"history_gap\"}";

  private final HarnessStore store;
  private final UUID nodeId;
  private final RealtimeEventSink realtime;

  private final BiFunction<Execution, UUID, String> publishHandoff;

  public PostgresqlLocalTurnJournal(
      HarnessStore store,
      UUID nodeId,
      RealtimeEventSink realtime,
      BiFunction<Execution, UUID, String> publishHandoff) {
    this.store = Objects.requireNonNull(store);
    this.nodeId = Objects.requireNonNull(nodeId);
    this.realtime = Objects.requireNonNull(realtime);
    this.publishHandoff = Objects.requireNonNull(publishHandoff);
  }

  public static AgentDriver driver(
      HarnessStore store,
      UUID nodeId,
      RealtimeEventSink realtime,
      EnvironmentLocalTurnClients clients,
      BiFunction<Execution, UUID, String> publishHandoff) {
    return new LocalAgentDriver(
        new LocalTurnWorker(
            clients, new PostgresqlLocalTurnJournal(store, nodeId, realtime, publishHandoff)));
  }

  @Override
  public LocalTurnWorker.Launch prepare(ClaimedWork claim, LocalTurnRouteIdentity route) {
    // Resolve the immutable cut while fenced, but never hold a DB transaction across relay I/O.
    Handoff handoff = commit(claim, route, Work::handoff);
    String context =
        handoff == null
            ? null
            : LocalHistoryHandoff.context(
                handoff.summary(), publishHandoff.apply(handoff.execution(), handoff.cut()));
    return commit(
        claim,
        route,
        work -> {
          var fact = work.fact;
          var turn = work.turn;
          if (fact != null && fact.state().confirmed() || fact == null && work.stopped()) {
            return null;
          }
          UUID daemon = turn.daemonInstanceId();
          UUID generation = turn.routeGeneration();
          if (fact == null) {
            if (work.stopped()) {
              return null;
            }
            if (context != null) {
              work.data.put("handoffContext", context);
              work.save();
            }
            daemon = UUID.fromString(route.daemonInstanceId());
            generation = route.routeGeneration();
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
          }
          var authorization =
              LocalLaunchAuthorization.newBuilder()
                  .setExecutionId(fact.executionId().toString())
                  .setDaemonInstanceId(daemon.toString())
                  .setRouteGeneration(generation.toString())
                  .setIssuedAtMillis(fact.registeredAt().toEpochMilli())
                  .build();
          var answer = work.data.path("answer");
          return new LocalTurnWorker.Launch(
              authorization,
              withHandoff(
                  LocalAgentDriver.decodePlan(turn.frozenPlan()),
                  work.data.path("handoffContext").asString(null)),
              turn.accepted(),
              turn.epoch() == null ? "" : turn.epoch(),
              turn.cursor(),
              work.stopped() || fact.abandonedAt() != null,
              work.data.has("answerReceipt") || answer.isMissingNode()
                  ? null
                  : new LocalTurnWorker.Answer(
                      UUID.fromString(answer.path("requestId").asString()),
                      answer.path("questionId").asString(),
                      answer.path("answerJson").asString()));
        });
  }

  @Override
  public void beforeStart(ClaimedWork claim, LocalTurnRouteIdentity route) {
    commit(
        claim,
        route,
        work -> {
          if (work.stopped()
              || work.turn.accepted()
              || work.turn.endEntryId() != null
              || work.fact == null
              || work.fact.state() != ExecutionExitState.UNCONFIRMED
              || !work.turn.routeGeneration().equals(route.routeGeneration())) {
            throw new ClaimLostSignal();
          }
          work.data.put("offered", true);
          work.save();
          return null;
        });
  }

  @Override
  public void beforeControl(
      ClaimedWork claim, LocalTurnRouteIdentity route, LocalTurnWorker.Answer answer) {
    commit(
        claim,
        route,
        work -> {
          if (work.fact.state().confirmed()
              || answer != null
                  && (work.stopped()
                      || work.turn.endEntryId() != null
                      || work.data.has("answerReceipt")
                      || !answer
                          .questionId()
                          .equals(work.data.path("question").path("requestId").asString())
                      || !answer
                          .requestId()
                          .toString()
                          .equals(work.data.path("answer").path("requestId").asString()))) {
            throw new ClaimLostSignal();
          }
          return null;
        });
  }

  @Override
  public void observe(ClaimedWork claim, LocalTurnRouteIdentity route, LocalTurnResult snapshot) {
    commit(
        claim,
        route,
        work -> {
          var state = snapshot.getState();
          if (state == LocalTurnState.LOCAL_TURN_NOT_STARTED) {
            if (work.stopped() && !work.turn.accepted() && !work.data.path("offered").asBoolean()) {
              work.exit(ExecutionExitState.NOT_STARTED);
            }
            return null;
          }
          // A known epoch, terminal or positive exit necessarily refers to an accepted generation.
          if (state == LocalTurnState.LOCAL_TURN_ACCEPTED
              || state == LocalTurnState.LOCAL_TURN_RUNNING
              || !snapshot.getStreamEpoch().isEmpty()
              || snapshot.hasTerminal()
              || snapshot.hasExit()) {
            work.local.accept(work.turn.id());
          }
          boolean replayable =
              snapshot.getHistory() == LocalTurnHistory.LOCAL_HISTORY_COMPLETE
                  && !snapshot.getStreamEpoch().isEmpty()
                  && (work.turn.epoch() == null
                      || work.turn.epoch().equals(snapshot.getStreamEpoch()))
                  && snapshot.getLastCursor() > work.turn.cursor();
          if (!replayable
              && (snapshot.hasTerminal()
                  || snapshot.hasExit() && snapshot.getExit().getConfirmed())) {
            if (work.turn.endEntryId() == null) {
              work.terminal(
                  snapshot.hasTerminal() ? snapshot.getTerminal().getEventJson() : GAP, true);
            }
            if (snapshot.hasExit() && snapshot.getExit().getConfirmed()) {
              work.exit(ExecutionExitState.REMOTE_ACKNOWLEDGED);
            }
          }
          JsonNode question = work.data.path("question");
          if (!question.isMissingNode()
              && !question.path("requestId").asString().equals(snapshot.getQuestionId())) {
            work.data.remove("question");
          }
          work.save();
          return null;
        });
  }

  @Override
  public void recordAnswer(
      ClaimedWork claim,
      LocalTurnRouteIdentity route,
      LocalTurnWorker.Answer answer,
      LocalTurnResult reply) {
    commit(
        claim,
        route,
        work -> {
          if (answer
              .requestId()
              .toString()
              .equals(work.data.path("answer").path("requestId").asString())) {
            work.data
                .putObject("answerReceipt")
                .put("error", reply.getErrorCode())
                .put("receipt", reply.getControlReceiptJson());
            if (reply.getQuestionId().isEmpty()) {
              work.data.remove("question");
            }
            work.save();
          }
          return null;
        });
  }

  @Override
  public void commitEvent(ClaimedWork claim, LocalTurnRouteIdentity route, AgentTurnEvent event) {
    commit(
        claim,
        route,
        work -> {
          if (!work.turn.id().toString().equals(event.getTurnId())) {
            throw new IllegalArgumentException("Local turn event belongs to another execution");
          }
          String nativeId = null;
          switch (event.getBodyCase()) {
            case RUNTIME_EVENT_JSON -> {
              if (!work.stopped() && work.turn.endEntryId() == null) {
                var frame = HarnessJson.STRICT_DECIMAL.readTree(event.getRuntimeEventJson());
                switch (frame.path("type").asString()) {
                  case "session" -> nativeId = frame.required("nativeSessionId").asString();
                  case "question" -> {
                    work.data.set("question", frame);
                    work.data.put("questionInteractionId", work.tx.nextId().toString());
                    work.data.put("questionCreatedAt", work.tx.now().toEpochMilli());
                    work.data.remove("answer");
                    work.data.remove("answerReceipt");
                    work.tx.threads().update(work.thread.touchVersion(work.tx.now()));
                  }
                  case "event" -> projectEvent(work, frame, event.getRuntimeEventJson());
                  default -> {}
                }
              }
            }
            case TERMINAL -> work.terminal(event.getTerminal().getEventJson(), false);
            case EXIT -> {
              if (event.getExit().getConfirmed()) {
                if (work.turn.endEntryId() == null) {
                  work.terminal(GAP, true);
                }
                work.exit(ExecutionExitState.REMOTE_ACKNOWLEDGED);
              }
            }
            case BODY_NOT_SET -> throw new IllegalArgumentException("Local turn event has no body");
          }
          work.local.advance(work.turn.id(), event.getStreamEpoch(), event.getCursor(), nativeId);
          work.save();
          return null;
        });
  }

  private void projectEvent(Work work, JsonNode frame, String json) {
    String checkpoint =
        LocalTurnProjection.runtimeEvent(work.data.path("projection").asString(null), json);
    work.data.put("projection", checkpoint);
    var delta = LocalTurnProjection.delta(frame, checkpoint);
    if (delta == null) {
      return;
    }
    long sequence = work.data.path("outputSequence").asLong(0) + 1;
    work.data.put("outputSequence", sequence);
    var now = work.tx.now();
    var threadId = work.thread.id();
    var turnId = work.turn.id();
    store.afterCommit(
        () -> {
          try {
            realtime.appendAll(
                List.of(
                    new RealtimeEvent.ModelDelta(threadId, turnId, 1, sequence, delta, now),
                    new RealtimeEvent.ModelCheckpoint(threadId, turnId, 1, sequence, now)));
          } catch (RuntimeException failure) {
            log.warn("Failed to publish Local turn output for {}", turnId, failure);
          }
        });
  }

  @Override
  public void yield(ClaimedWork claim) {
    try {
      commit(
          claim,
          null,
          work -> {
            if (work.fact != null && work.fact.state().confirmed()
                || work.fact == null && work.stopped()) {
              fence(work.tx, claim);
              work.tx.work().complete(claim);
              return null;
            }
            fence(work.tx, claim);
            work.tx.work().reschedule(claim, RECHECK);
            return null;
          },
          false);
    } catch (ClaimLostSignal lost) {
      // No side effect after ownership changes.
    }
  }

  private <T> T commit(
      ClaimedWork claim, LocalTurnRouteIdentity route, Function<Work, T> mutation) {
    return commit(claim, route, mutation, true);
  }

  private <T> T commit(
      ClaimedWork claim,
      LocalTurnRouteIdentity route,
      Function<Work, T> mutation,
      boolean finalFence) {
    return store.transaction(
        tx -> {
          if (route != null) {
            requireRoute((PostgresqlHarnessTransaction) tx, route);
          }
          var local = tx.driverStorage(LocalAgentDriver.ID, LocalTurnStore.class);
          var initial = local.find(claim.target().id()).orElseThrow(ClaimLostSignal::new);
          if (!initial.environmentId().equals(claim.requiredEnvironmentId().value())) {
            throw new ClaimLostSignal();
          }
          ExecutionExitLedger.lockAncestorChain(tx, initial.threadId());
          var thread = tx.threads().find(initial.threadId()).orElseThrow(ClaimLostSignal::new);
          var turn = local.lock(initial.id()).orElseThrow(ClaimLostSignal::new);
          T result = mutation.apply(new Work(tx, local, turn, thread));
          if (finalFence) {
            fence(tx, claim);
          }
          return result;
        });
  }

  private void requireRoute(PostgresqlHarnessTransaction tx, LocalTurnRouteIdentity route) {
    // Route replacement and this short write transaction serialize. Work token fencing alone
    // cannot detect a route move while the old claim has not expired yet.
    if (tx.queryOne(
            """
        select 1 from environment_connection where environment_id = ? and owner_node_id = ?
          and daemon_instance_id = ? and route_generation = ? and status = 'READY'
          and lease_until > statement_timestamp() for share
        """,
            (rs, row) -> rs.getInt(1),
            route.environmentId(),
            nodeId,
            UUID.fromString(route.daemonInstanceId()),
            route.routeGeneration())
        .isEmpty()) {
      throw new ClaimLostSignal();
    }
  }

  private static void fence(HarnessStore.Transaction tx, ClaimedWork claim) {
    if (tx.work().lockClaimed(claim).isEmpty()) {
      throw new ClaimLostSignal();
    }
  }

  private static LocalTurnPlan withHandoff(LocalTurnPlan plan, String context) {
    if (context == null) {
      return plan;
    }
    var builder = plan.toBuilder();
    if (plan.getNativeSessionId().isEmpty()) {
      builder.setInjectedContext(plan.getInjectedContext() + "\n\n" + context);
    } else {
      builder.setFreshSessionContext(plan.getFreshSessionContext() + "\n\n" + context);
    }
    return builder.build();
  }

  private record Handoff(Execution execution, UUID cut, String summary) {}

  private static final class Work {
    final HarnessStore.Transaction tx;
    final LocalTurnStore local;
    final Turn turn;
    final ThreadState thread;
    final ExecutionExitFact fact;
    final ObjectNode data;

    Work(HarnessStore.Transaction tx, LocalTurnStore local, Turn turn, ThreadState thread) {
      this.tx = tx;
      this.local = local;
      this.turn = turn;
      this.thread = thread;
      this.fact = tx.exits().find(turn.id()).orElse(null);
      var journal = HarnessJson.STRICT_DECIMAL.readTree(turn.frozenPlan()).get("journal");
      this.data =
          journal == null ? HarnessJson.STRICT_DECIMAL.createObjectNode() : (ObjectNode) journal;
    }

    Handoff handoff() {
      if (fact != null || stopped() || turn.endEntryId() != null) {
        return null;
      }
      var identity =
          ((TurnStartPayload) tx.entries().find(turn.startEntryId()).orElseThrow().payload())
              .identity();
      var cut = identity.acceptedHeadEntryId();
      if (tx.entries().find(cut).orElseThrow().payload() instanceof RootPayload) {
        return null;
      }
      var placement = identity.placement();
      var execution =
          new Execution(
              turn.id(),
              identity.actorId(),
              turn.sessionId(),
              thread.rootThreadId(),
              HarnessTurnAuthorization.authorizedSpace(identity.authorizationSource()),
              placement.environmentId(),
              placement.cwd());
      return new Handoff(execution, cut, LocalHistoryHandoff.summarize(tx.entries().loadPath(cut)));
    }

    boolean stopped() {
      return thread.executionControl().isStopped()
          || data.path("stop").asBoolean()
          || fact != null && (fact.abandonedAt() != null || fact.accessRevokedAt() != null);
    }

    void save() {
      local.journal(turn.id(), data.toString());
    }

    void terminal(String json, boolean gap) {
      if (turn.endEntryId() != null || stopped()) {
        return;
      }
      var current = tx.entries().loadCurrent(thread.headEntryId());
      if (current.openTurnStartEntry() == null
          || !current.openTurnStartEntry().id().equals(turn.startEntryId())) {
        throw new IllegalStateException("Local turn no longer owns the open history boundary");
      }
      var result = LocalTurnProjection.terminal(data.path("projection").asString(null), json, gap);
      var commit = DriverCommits.of(tx, LocalAgentDriver.ID, thread.id());
      UUID head = thread.headEntryId();
      for (var payload : result.beforeEnd()) {
        UUID next = commit.nextId();
        commit.insertEntry(new Entry(next, turn.sessionId(), head, payload, commit.now()));
        head = next;
      }
      UUID end = commit.nextId();
      commit.insertEntry(
          new Entry(
              end,
              turn.sessionId(),
              head,
              new TurnEndPayload(
                  turn.startEntryId(), result.outcome(), false, result.reason(), null),
              commit.now()));
      tx.threads().update(thread.advanceHead(end, tx.now()));
      local.end(turn.id(), end, result.status());
      data.remove("question");
      data.remove("projection");
      if (gap) {
        data.put("historyGap", true);
      }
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
          && "SUCCEEDED".equals(ended.terminalStatus())
          && fact.abandonedAt() == null
          && evidence == ExecutionExitState.REMOTE_ACKNOWLEDGED) {
        TurnIdentity identity =
            ((TurnStartPayload) tx.entries().find(turn.startEntryId()).orElseThrow().payload())
                .identity();
        local.bind(
            LocalAgentDriver.binding(
                thread, identity, ended.endEntryId(), ended.nativeSessionId()));
      }
      ExecutionExitLedger.advanceAfterConfirmation(tx, thread.id(), confirmation);
      if (!stopped()) {
        tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
      }
    }
  }
}
