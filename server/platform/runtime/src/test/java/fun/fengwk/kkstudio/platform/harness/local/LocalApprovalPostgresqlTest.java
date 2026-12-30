package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.connectEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.jdbc;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.localPreparation;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.support.JdbcTransactionManager;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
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
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker.Decision;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingInteractionQuery.Approval;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnJournal.Prepared;
import fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.Seed;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Native approvals from arrival to delivery, on the real schema. */
class LocalApprovalPostgresqlTest {
  private final HarnessStore store = resetStore();
  private final EnvironmentId environment = EnvironmentId.of(nextTestId());
  private final Long runId = nextTestId();
  private final UUID node = UUID.randomUUID();
  private final Route route = new Route(environment.value(), UUID.randomUUID(), UUID.randomUUID());
  private final Seed seed = seed(true);
  private final HarnessRuntime runtime =
      new HarnessRuntime(
          store,
          new DriverRegistry(
              new LocalAgentDriver(mock(LocalTurnWorker.class)), new FakeAgentDriver("builtin")),
          () -> new CompactionConfig(1024));
  private final PostgresqlLocalTurnJournal journal =
      new PostgresqlLocalTurnJournal(
          store,
          node,
          ignored -> {},
          new FixedPreparation(),
          () -> new DriverRegistry(new FakeAgentDriver("local")));
  private final LocalInteractionService service =
      new LocalInteractionService(
          runtime,
          store,
          mock(HarnessTurnAuthorization.class),
          new JdbcTransactionManager(jdbc().getDataSource()));
  private final StudioPrincipal actor = new StudioPrincipal(seed.actor(), StudioRole.USER);
  private long cursor;

  @Test
  void deliversTheRecordedDecisionUntilItSettlesAndForgetsTheRequestWhenItCloses() {
    var claim = claim();
    assertTrue(journal.prepare(claim, route).approvals());
    commit(claim, session());
    commit(claim, approval("approval-1", "rm -rf build"));

    var pending = pending().getFirst();
    assertEquals("approval-1", pending.approvalId());
    assertEquals(
        "{\"command\":\"rm -rf build\"}", pending.entry().path("argumentsJson").asString());
    assertNull(journal.nextDecision(claim, route));

    UUID decisionId = UUID.randomUUID();
    decide("approval-1", decisionId, false, "keep it");
    decide("approval-1", decisionId, false, "keep it");
    assertReason(
        "LOCAL_APPROVAL_ALREADY_DECIDED",
        () -> decide("approval-1", UUID.randomUUID(), true, null));
    assertTrue(pending().isEmpty());

    var decision = new Decision("approval-1", false, "keep it");
    assertEquals(decision, journal.nextDecision(claim, route));
    assertFalse(journal.recordDecision(claim, route, decision, reply("", "")));
    assertEquals(decision, journal.nextDecision(claim, route));
    assertTrue(journal.recordDecision(claim, route, decision, reply("accepted", "")));
    assertNull(journal.nextDecision(claim, route));

    commit(claim, closed("approval-1"));
    assertReason("LOCAL_APPROVAL_NOT_ACTIVE", () -> decide("approval-1", decisionId, false, null));
  }

  @Test
  void asksAgainWhenTheNativeProgramRefusesTheDecision() {
    var claim = claim();
    journal.prepare(claim, route);
    commit(claim, session());
    commit(claim, approval("approval-1", "ls"));
    decide("approval-1", UUID.randomUUID(), true, null);
    var decision = journal.nextDecision(claim, route);

    assertTrue(journal.recordDecision(claim, route, decision, reply("rejected", "unsupported")));

    assertNull(journal.nextDecision(claim, route));
    assertEquals("unsupported", pending().getFirst().entry().path("error").asString());
    decide("approval-1", UUID.randomUUID(), false, null);
    assertEquals(new Decision("approval-1", false, ""), journal.nextDecision(claim, route));
  }

  @Test
  void yoloAllowsNewRequestsButLeavesTheShownOneToTheUser() {
    var claim = claim();
    journal.prepare(claim, route);
    commit(claim, session());
    commit(claim, approval("approval-1", "first"));

    runtime.setTurnYolo(seed.threadId(), seed.controlId(), seed.actor(), true);
    commit(claim, approval("approval-2", "second"));

    assertEquals(List.of("approval-1"), pending().stream().map(Approval::approvalId).toList());
    assertEquals(new Decision("approval-2", true, ""), journal.nextDecision(claim, route));
  }

  @Test
  void aYoloRunStartsWithoutNativeApprovals() {
    runtime.setTurnYolo(seed.threadId(), seed.controlId(), seed.actor(), true);

    assertFalse(journal.prepare(claim(), route).approvals());
  }

  @Test
  void onlyTheActorSeesARequestAndStoppingWithdrawsIt() {
    var claim = claim();
    journal.prepare(claim, route);
    commit(claim, session());
    commit(claim, approval("approval-1", "ls"));
    var query = new LocalPendingInteractionQuery(jdbc());
    var zero = Long.valueOf(0);
    assertTrue(query.approvals(nextTestId(), null, Instant.EPOCH, zero, 10).isEmpty());
    var first = pending().getFirst();
    assertTrue(
        query
            .approvals(seed.actor(), null, first.createdAt(), first.interactionId(), 10)
            .isEmpty());

    runtime.stopRoot(seed.threadId());

    assertTrue(pending().isEmpty());
    assertReason(
        "LOCAL_APPROVAL_NOT_ACTIVE", () -> decide("approval-1", UUID.randomUUID(), true, null));
  }

  private Seed seed(boolean approvals) {
    seedEnvironment(environment.value());
    var preparation =
        (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(localPreparation(environment));
    ((ObjectNode) preparation.at("/local/runtimeCapabilities")).put("approvals", approvals);
    var created = seedLocalTurn(store, environment, runId, preparation.toString());
    connectEnvironment(environment, node, route.instance(), route.generation());
    return created;
  }

  private ClaimedWork claim() {
    return store.transaction(
        tx ->
            tx.work()
                .claimNext(LocalTurnWorker.TYPE, UUID.randomUUID(), Duration.ofMinutes(2), node)
                .orElseThrow());
  }

  private List<Approval> pending() {
    return new LocalPendingInteractionQuery(jdbc())
        .approvals(seed.actor(), seed.threadId(), Instant.EPOCH, Long.valueOf(0), 10);
  }

  private void decide(String approvalId, UUID decisionId, boolean allow, String reason) {
    service.decide(actor, seed.threadId(), runId, approvalId, decisionId, allow, reason);
  }

  private static void assertReason(String reason, Runnable action) {
    assertEquals(reason, assertThrows(DomainException.class, action::run).reason());
  }

  private void commit(ClaimedWork claim, ObjectNode frame) {
    frame.put("streamEpoch", "e").put("seq", ++cursor);
    journal.commitEvents(
        claim,
        route,
        List.of(new Event(runId, "e", cursor, EventKind.RECORD, frame.toString(), false)));
  }

  private static ObjectNode session() {
    return frame(
        """
        {"type":"session","nativeSessionId":"native",
         "capabilities":{"answer":true,"approve":true,"steer":false,"stopJob":false}}
        """);
  }

  private static ObjectNode approval(String id, String command) {
    var frame =
        frame(
            """
            {"type":"approval","tool":"Bash","subagent":false,
             "action":{"kind":"run_command"}}
            """);
    frame.put("requestId", id);
    frame.put(
        "input", HarnessJson.STRICT_DECIMAL.createObjectNode().put("command", command).toString());
    return frame;
  }

  private static ObjectNode closed(String id) {
    return frame("{\"type\":\"approval_closed\",\"outcome\":\"denied\"}").put("requestId", id);
  }

  private static ObjectNode frame(String json) {
    return (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(json);
  }

  private static Snapshot reply(String kind, String code) {
    String receipt = kind.isEmpty() ? "" : "{\"kind\":\"" + kind + "\",\"code\":\"" + code + "\"}";
    return new Snapshot(
        State.RUNNING,
        History.COMPLETE,
        "e",
        0,
        0,
        "",
        receipt,
        "",
        null,
        false,
        NoStart.UNSPECIFIED);
  }

  private static final class FixedPreparation implements PostgresqlLocalTurnJournal.Preparation {
    @Override
    public Prepared<PreparedPlan> prepare(
        Execution execution,
        LocalTurnPlan plan,
        Long cut,
        String summary,
        List<LocalTurnPlan.Input> history) {
      return new Prepared<>(
          new PreparedPlan(plan, new Input("hi", List.of()), null, List.of()), List.of());
    }

    @Override
    public Prepared<Input> input(Execution execution, List<LocalTurnPlan.Input> inputs) {
      return new Prepared<>(new Input("hi", List.of()), List.of());
    }
  }
}
