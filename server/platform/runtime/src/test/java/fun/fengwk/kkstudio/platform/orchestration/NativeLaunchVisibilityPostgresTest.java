package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.session;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.threadState;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.history.HistoryBodyMessages;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;
import fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Real PG verification of public native-fact JSON, fork survival after source auth deletion and
 * blob refs.
 */
class NativeLaunchVisibilityPostgresTest {

  @Test
  void publicJsonAndForkSurviveWithoutSourceIdentityOrAuthorization() {
    HarnessStore store = LocalTurnStoreTestSupport.resetStore();
    var jdbc = LocalTurnStoreTestSupport.jdbc();
    UUID userId = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user(id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        userId,
        userId.toString().replace("-", ""));

    UUID agentId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();
    UUID controlId = UUID.randomUUID();
    UUID runUuid = UUID.randomUUID();
    UUID blobId = UUID.randomUUID();
    UUID turn2StartId = UUID.randomUUID();
    UUID cutEndId = UUID.randomUUID();
    assertFalse(runUuid.equals(controlId));

    var settings =
        new BranchSettings(agentId, new ExecutionSelection("local", "{\"runtime\":\"claude\"}"));
    var identity =
        new TurnIdentity(
            controlId,
            userId,
            UUID.randomUUID(),
            new TurnIdentity.AgentRef(agentId, userId, "local"),
            null,
            List.of(),
            0);
    UUID launchEntryId = UUID.randomUUID();
    UUID terminalEntryId = UUID.randomUUID();
    var launchPayload =
        NativeLaunchPayload.execution(
            identity,
            settings,
            threadId,
            List.of(
                new AgentMessage(
                    AgentMessageRole.USER,
                    List.of(
                        new TextMessageContent("fork launch text"),
                        ResourceMessageContent.media(blobId, "photo.png")))));

    store.transaction(
        tx -> {
          var now = tx.now();
          UUID rootId = UUID.randomUUID();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(new Entry(rootId, sessionId, null, new RootPayload(settings), now));
          tx.entries().insert(new Entry(launchEntryId, sessionId, rootId, launchPayload, now));
          tx.entries()
              .insert(
                  new Entry(
                      terminalEntryId,
                      sessionId,
                      launchEntryId,
                      NativeTerminalPayload.execution(
                          identity,
                          threadId,
                          NativeTerminalStatus.FAILED,
                          new AssistantError("LAUNCH_FAILED", "private native failure detail"),
                          List.of(AgentMessage.user("fork unanswered text"))),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      turn2StartId,
                      sessionId,
                      terminalEntryId,
                      TurnStartPayload.execution(
                          TurnStartReason.INPUT, settings, threadId, null, identity),
                      now));
          UUID user2 = UUID.randomUUID();
          tx.entries()
              .insert(
                  new Entry(
                      user2,
                      sessionId,
                      turn2StartId,
                      new MessagePayload(AgentMessage.user("turn2 input"), null, null),
                      now));
          UUID assistant2 = UUID.randomUUID();
          tx.entries()
              .insert(
                  new Entry(
                      assistant2,
                      sessionId,
                      user2,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(new TextMessageContent("turn2 reply"))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                          null),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      cutEndId,
                      sessionId,
                      assistant2,
                      new TurnEndPayload(turn2StartId, TurnEndOutcome.COMPLETED, false, null),
                      now));
          tx.threads().insert(threadState(threadId, sessionId, cutEndId, 1, 0, now, now));
          return null;
        });

    Entry storedLaunch = store.readSnapshot(tx -> tx.entries().find(launchEntryId).orElseThrow());
    Entry storedTerminal =
        store.readSnapshot(tx -> tx.entries().find(terminalEntryId).orElseThrow());
    assertNotNull(((NativeLaunchPayload) storedLaunch.payload()).identity());

    JsonNode publicLaunch =
        HarnessRuntimeResponseMapper.toEntryDto(
                storedLaunch, null, HarnessResponseCatalog.Lookup.empty())
            .getPayload();
    assertFalse(publicLaunch.has("identity"), publicLaunch.toString());
    assertEquals(controlId.toString(), publicLaunch.path("turnId").asString());
    assertTrue(publicLaunch.toString().contains("fork launch text"));
    assertFalse(publicLaunch.toString().contains("\"runtime\""));

    JsonNode publicTerminal =
        HarnessRuntimeResponseMapper.toEntryDto(
                storedTerminal, null, HarnessResponseCatalog.Lookup.empty())
            .getPayload();
    assertFalse(publicTerminal.has("identity"), publicTerminal.toString());
    assertEquals("LAUNCH_FAILED", publicTerminal.path("error").path("code").asString());
    assertEquals(
        VisibleHistory.publicErrorMessage("LAUNCH_FAILED"),
        publicTerminal.path("error").path("message").asString());
    assertFalse(publicTerminal.toString().contains("private native failure detail"));
    assertTrue(publicTerminal.toString().contains("fork unanswered text"));

    assertEquals(List.of(blobId), SessionEntryResources.blobIds(List.of(storedLaunch)));

    var runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("local")), () -> null);
    UUID forkSessionId = UUID.randomUUID();
    UUID forkThreadId = UUID.randomUUID();
    var fork =
        runtime.createForkedSession(
            forkSessionId, forkThreadId, "fork", threadId, cutEndId, id -> {}, (s, entries) -> {});

    List<Entry> forkEntries =
        store.readSnapshot(tx -> tx.entries().loadPath(fork.headEntryId())).entries();
    assertTrue(
        forkEntries.stream()
            .anyMatch(
                e ->
                    e.payload() instanceof NativeLaunchPayload l
                        && l.identity() == null
                        && l.input().toString().contains("fork launch text")));
    assertEquals(0, countAuthRows(forkSessionId));
    assertTrue(SessionEntryResources.blobIds(forkEntries).contains(blobId));

    // Delete source auth rows, thread, entries, session and even the source user row in one tx /
    // after tx.
    store.transaction(
        tx -> {
          var pg = (PostgresqlHarnessTransaction) tx;
          pg.updateJdbc(
              "delete from harness_control_authorization where session_id = ?", sessionId);
          pg.updateJdbc("delete from harness_thread where session_id = ?", sessionId);
          pg.updateJdbc("delete from harness_entry where session_id = ?", sessionId);
          pg.updateJdbc("delete from harness_session where id = ?", sessionId);
          return null;
        });
    jdbc.update("delete from studio_user where id = ?", userId);
    assertEquals(0, countAuthRows(sessionId));

    EntryPath reloadedFork = store.readSnapshot(tx -> tx.entries().loadPath(fork.headEntryId()));
    assertTrue(
        reloadedFork.entries().stream()
            .anyMatch(
                e ->
                    e.payload() instanceof NativeLaunchPayload l
                        && l.identity() == null
                        && l.input().toString().contains("fork launch text")));
    assertTrue(
        reloadedFork.entries().stream()
            .anyMatch(
                e ->
                    e.payload() instanceof NativeTerminalPayload t
                        && t.identity() == null
                        && t.unansweredInput().toString().contains("fork unanswered text")));
    assertTrue(SessionEntryResources.blobIds(reloadedFork.entries()).contains(blobId));
    boolean sawLaunchBody =
        HistoryBodyMessages.bodyMessages(reloadedFork.entries()).stream()
            .anyMatch(m -> m.toString().contains("fork launch text"));
    assertTrue(sawLaunchBody);
  }

  private static int countAuthRows(UUID sessionId) {
    Integer count =
        LocalTurnStoreTestSupport.jdbc()
            .queryForObject(
                "select count(*) from harness_control_authorization where session_id = ?",
                Integer.class,
                sessionId);
    return count == null ? 0 : count;
  }
}
