package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.jdbc;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.privateStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore.Execution;
import fun.fengwk.kkstudio.harness.local.LocalStepFrame;
import fun.fengwk.kkstudio.harness.local.LocalStepProtocol;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.LocalSubagentDTO.Status;
import fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.Seed;

import java.util.List;
import java.util.function.BiConsumer;

/** Subagent content on the real schema: written once, read incrementally, kept with its Thread. */
class LocalSubagentPostgresqlTest {
  private final HarnessStore store = resetStore();
  private final EnvironmentId environment = EnvironmentId.of(nextTestId());
  private final Long runId = nextTestId();
  private final Seed seed = seed();
  private final LocalSubagentQuery query = new LocalSubagentQuery(jdbc());

  @Test
  void laterReadsReturnOnlyWhatChanged() {
    save(1, "\"subagentId\":\"s\",\"callId\":\"c\",\"title\":\"Read\",\"status\":\"RUNNING\"");
    item(2, "\"index\":0,\"kind\":\"text\",\"text\":\"Looking\"");
    item(3, "\"index\":1,\"kind\":\"tool\"," + tool("started", ""));

    var first = query.content(seed.threadId(), runId, "s", 0).orElseThrow();
    assertEquals(3, first.revision());
    assertEquals("Looking", first.items().getFirst().text());
    assertEquals("started", first.items().getLast().tool().state());
    assertNull(first.subagent().endedAt());

    item(4, "\"index\":1,\"kind\":\"tool\"," + tool("ended", ",\"result\":\"ok\""));
    save(5, "\"subagentId\":\"s\",\"callId\":\"c\",\"title\":\"Read\",\"status\":\"COMPLETED\"");

    var second = query.content(seed.threadId(), runId, "s", first.revision()).orElseThrow();
    assertEquals(4, second.revision());
    assertEquals(List.of(1), second.items().stream().map(change -> change.index()).toList());
    assertEquals("ok", second.items().getFirst().tool().result());
    assertEquals(Status.COMPLETED, second.subagent().status());
    assertNotNull(second.subagent().endedAt());
    assertTrue(query.content(nextTestId(), runId, "s", 0).isEmpty());
  }

  @Test
  void lostEventsLeaveTheRunIntactAndMarkTheContentIncomplete() {
    item(2, "\"index\":0,\"kind\":\"text\",\"text\":\"never announced\"");
    assertTrue(query.list(seed.threadId()).isEmpty());

    save(3, "\"subagentId\":\"s\",\"status\":\"RUNNING\"");
    write((local, run) -> local.markSubagentIncomplete(runId, "s"));
    save(4, "\"subagentId\":\"s\",\"status\":\"RUNNING\"");

    assertTrue(query.list(seed.threadId()).getFirst().incomplete());
  }

  @Test
  void theEndOfARunSettlesItsSubagentsAndDeletingTheThreadRemovesThem() {
    save(1, "\"subagentId\":\"s\",\"status\":\"RUNNING\"");
    item(2, "\"index\":0,\"kind\":\"text\",\"text\":\"x\"");

    write((local, run) -> local.end(runId, seed.input(), "FAILED"));

    assertEquals(Status.UNKNOWN, query.list(seed.threadId()).getFirst().status());
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          var local = privateStore(tx);
          local.lock(runId).orElseThrow();
          local.deleteThread(seed.threadId());
          return null;
        });
    assertTrue(query.list(seed.threadId()).isEmpty());
    assertEquals(
        0, jdbc().queryForObject("select count(*) from local_subagent_item", Integer.class));
  }

  private Seed seed() {
    seedEnvironment(environment.value());
    return seedLocalTurn(store, environment, runId);
  }

  private void save(long seq, String fields) {
    write(
        (local, run) ->
            local.saveSubagent(run, (LocalStepFrame.Subagent) frame("subagent", seq, fields)));
  }

  private void item(long seq, String fields) {
    write(
        (local, run) ->
            local.saveSubagentItem(
                runId,
                (LocalStepFrame.SubagentItem)
                    frame("subagent_item", seq, "\"subagentId\":\"s\"," + fields)));
  }

  private void write(BiConsumer<LocalExecutionStore, Execution> action) {
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          var local = privateStore(tx);
          action.accept(local, local.lock(runId).orElseThrow());
          return null;
        });
  }

  private static LocalStepFrame frame(String type, long seq, String fields) {
    return LocalStepProtocol.decode(
        "{\"type\":\"" + type + "\",\"streamEpoch\":\"e\",\"seq\":" + seq + "," + fields + "}");
  }

  private static String tool(String state, String result) {
    return "\"tool\":{\"callId\":\"x\",\"tool\":\"Read\",\"action\":{\"kind\":\"read_file\"},"
        + "\"state\":\""
        + state
        + "\""
        + result
        + "}";
  }
}
