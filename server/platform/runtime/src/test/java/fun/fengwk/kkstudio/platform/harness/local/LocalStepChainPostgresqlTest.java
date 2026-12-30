package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.*;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.*;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;
import fun.fengwk.kkstudio.platform.harness.builtin.store.BuiltinActiveRoots;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;
import fun.fengwk.kkstudio.platform.harness.store.EligibilityFixture;
import fun.fengwk.kkstudio.platform.harness.store.HarnessExecutionEligibility;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery;
import fun.fengwk.kkstudio.platform.harness.store.LiveJobThreads;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

class LocalStepChainPostgresqlTest {
  @Test
  void replaysUnsteeredUnstoppedRecordingsThroughWorkerAndJournal() throws Exception {
    var scenarios =
        HarnessJson.STRICT_DECIMAL
            .readTree(
                Files.readString(
                    Path.of(
                        "../../harness/agent-local/src/test/resources/bridge-scenarios/scenarios.json")))
            .path("scenarios");
    int tested = 0;
    for (var scenario : scenarios) {
      var frames = new ArrayList<String>();
      boolean supported = true;
      for (var packed : scenario.path("frames")) {
        var frame = (ObjectNode) packed.deepCopy();
        if (frame.path("type").asString().equals("input")
            || frame.path("outcome").path("kind").asString().equals("aborted")) {
          supported = false;
        }
        if (frame.has("textRepeat")) {
          var repeat = frame.remove("textRepeat");
          frame.put("text", repeat.path("value").asString().repeat(repeat.path("count").asInt()));
        }
        frames.add(frame.toString());
      }
      if (!supported) {
        continue;
      }
      tested++;
      var store = resetStore();
      var environment = EnvironmentId.of(nextTestId());
      seedEnvironment(environment.value());
      Long runId = nextTestId();
      var seed = seedLocalTurn(store, environment, runId);
      UUID node = UUID.randomUUID();
      var route = new Route(environment.value(), UUID.randomUUID(), UUID.randomUUID());
      connectEnvironment(environment, node, route.instance(), route.generation());
      var connection = new RecordingConnection(route, runId, frames);
      var preparation = mock(PostgresqlLocalTurnJournal.Preparation.class);
      when(preparation.prepare(any(), any(), any(), any(), any()))
          .thenAnswer(
              call ->
                  new PostgresqlLocalTurnJournal.Prepared<>(
                      new PreparedPlan(
                          call.getArgument(1), new Input("fixture", List.of()), null, List.of()),
                      List.of()));
      when(preparation.authorizedReferences(any(), any())).thenReturn(true);
      var registry = new DriverRegistry(new FakeAgentDriver("builtin"));
      var journal =
          new PostgresqlLocalTurnJournal(store, node, ignored -> {}, preparation, () -> registry);
      LocalTurnGateway gateway = ignored -> Optional.of(connection);
      ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
      var lease = new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10));
      var worker =
          new LocalTurnWorker(store, gateway, journal, () -> lease, scheduler, Runnable::run);
      UUID replacementNode = UUID.randomUUID();
      var replacementJournal =
          new PostgresqlLocalTurnJournal(
              store, replacementNode, ignored -> {}, preparation, () -> registry);
      var replacementWorker =
          new LocalTurnWorker(
              store, gateway, replacementJournal, () -> lease, scheduler, Runnable::run);
      var driver = new LocalAgentDriver(worker);
      var runtime =
          new HarnessRuntime(
              store,
              new DriverRegistry(driver, new FakeAgentDriver("builtin")),
              () -> new CompactionConfig(1024));
      var random = new Random(110);
      var statuses = new ArrayList<ThreadRuntimeStatus>();
      var expectedActions = new ArrayList<LocalStepAction>();
      var projected = LocalStepCheckpoint.initial();
      var projector = new LocalStepProjector("claude");
      for (String frame : frames) {
        var projection = projector.apply(projected, LocalStepProtocol.decode(frame));
        projected = projection.checkpoint();
        expectedActions.addAll(projection.actions());
      }

      while (connection.visible < connection.events.size()) {
        int nextVisible =
            Math.min(connection.events.size(), connection.visible + 1 + random.nextInt(5));
        for (int index = connection.visible; index < nextVisible; index++) {
          var event = connection.events.get(index);
          if (event.json() != null
              && Set.of("waiting", "resumed")
                  .contains(
                      HarnessJson.STRICT_DECIMAL.readTree(event.json()).path("type").asString())) {
            nextVisible = index + 1;
            break;
          }
        }
        connection.visible = nextVisible;
        store.transaction(
            tx -> {
              tx.threads().lock(seed.threadId()).orElseThrow();
              tx.work().request(new WorkTarget(LocalTurnWorker.TYPE, runId), environment);
              return null;
            });
        UUID claimNode =
            tested <= 2 && connection.visible > connection.events.size() / 2
                ? replacementNode
                : node;
        connectEnvironment(environment, claimNode, route.instance(), route.generation());
        ClaimedWork claim =
            store.transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            LocalTurnWorker.TYPE,
                            UUID.randomUUID(),
                            Duration.ofMinutes(2),
                            claimNode)
                        .orElseThrow());
        (claimNode.equals(node) ? worker : replacementWorker).accept(claim);
        var snapshot = runtime.getThreadSnapshot(seed.threadId());
        assertNotNull(snapshot);
        statuses.add(snapshot.runtimeStatus());
        var attempt = runtime.generationAttempt(seed.threadId());
        if (snapshot.generation() == null) {
          assertTrue(attempt.isEmpty());
        } else {
          assertEquals(snapshot.generation().generationId(), attempt.orElseThrow().generationId());
          assertEquals(snapshot.generation().attempt(), attempt.orElseThrow().attempt());
          assertEquals(snapshot.generation().status(), attempt.orElseThrow().status());
          var output =
              HarnessRuntimeResponseMapper.toSnapshotDto(
                      snapshot, Map.of(), HarnessResponseCatalog.Lookup.empty())
                  .getActiveAssistantOutput();
          assertEquals(snapshot.generation().outputContents().size(), output.getContents().size());
          for (var tool : output.getContents().stream().filter(c -> c.getTool() != null).toList()) {
            assertEquals("native", tool.getTool().getRendererKey());
            assertNotNull(tool.getTool().getDetailsJson());
          }
        }
        if (snapshot.runtimeStatus() == ThreadRuntimeStatus.WAITING) {
          assertFalse(snapshot.jobs().isEmpty());
          assertNull(snapshot.generation());
          Long head = snapshot.thread().headEntryId();
          store.transaction(
              tx -> {
                tx.threads().lock(seed.threadId()).orElseThrow();
                tx.work().request(new WorkTarget(WorkTargetType.THREAD, seed.threadId()));
                return null;
              });
          var threadClaim =
              store.transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.THREAD,
                              UUID.randomUUID(),
                              Duration.ofMinutes(2),
                              claimNode)
                          .orElseThrow());
          new ThreadProcessor(
                  store,
                  new DriverRegistry(driver, new FakeAgentDriver("builtin")),
                  new ThreadProcessorConfig(
                      () -> Duration.ofMillis(1), () -> new CompactionConfig(1024)))
              .process(threadClaim);
          assertEquals(head, runtime.getThreadSnapshot(seed.threadId()).thread().headEntryId());
        }

        var live =
            store.readSnapshot(
                tx ->
                    driver.liveExecution(
                        DriverCommits.storageOf(tx, driver.id()),
                        tx.threads().find(seed.threadId()).orElseThrow()));
        if (live.isPresent() && live.get().waiting()) {
          assertFalse(live.get().jobs().isEmpty());
        }
      }
      assertEquals(
          ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(seed.threadId()).runtimeStatus());
      final var expectedCheckpoint = projected;
      if (frames.stream()
          .anyMatch(
              frame ->
                  HarnessJson.STRICT_DECIMAL
                      .readTree(frame)
                      .path("type")
                      .asString()
                      .equals("waiting"))) {
        assertTrue(statuses.contains(ThreadRuntimeStatus.WAITING));
        assertTrue(statuses.contains(ThreadRuntimeStatus.RUNNING));
        if (frames.stream()
            .anyMatch(
                frame ->
                    HarnessJson.STRICT_DECIMAL
                        .readTree(frame)
                        .path("type")
                        .asString()
                        .equals("resumed"))) {
          int cursor = 0;
          var expected =
              List.of(
                  ThreadRuntimeStatus.RUNNING,
                  ThreadRuntimeStatus.WAITING,
                  ThreadRuntimeStatus.RUNNING,
                  ThreadRuntimeStatus.IDLE);
          for (var status : statuses) {
            if (cursor < expected.size() && status == expected.get(cursor)) {
              cursor++;
            }
          }
          assertEquals(expected.size(), cursor, scenario.path("name").asString() + statuses);
        }
      }

      store.readSnapshot(
          tx -> {
            var thread = tx.threads().find(seed.threadId()).orElseThrow();
            assertTrue(expectedCheckpoint.ended());
            var path = tx.entries().loadPath(thread.headEntryId());
            assertEquals(
                expectedCheckpoint.lastClosedStep(),
                path.entries().stream().filter(e -> e.payload() instanceof TurnEndPayload).count());
            assertTrue(tx.commands().listQueued(thread.id()).isEmpty());
            assertEquals(
                expectedActions.stream()
                    .filter(LocalStepAction.WriteReceipt.class::isInstance)
                    .map(LocalStepAction.WriteReceipt.class::cast)
                    .map(LocalStepAction.WriteReceipt::receipt)
                    .toList(),
                path.entries().stream()
                    .map(Entry::payload)
                    .filter(NotificationPayload.class::isInstance)
                    .map(NotificationPayload.class::cast)
                    .map(NotificationPayload::job)
                    .toList());
            assertEquals(
                expectedActions.stream()
                    .filter(LocalStepAction.CloseStep.class::isInstance)
                    .map(LocalStepAction.CloseStep.class::cast)
                    .flatMap(c -> c.contents().stream())
                    .filter(TextMessageContent.class::isInstance)
                    .toList(),
                path.entries().stream()
                    .map(Entry::payload)
                    .filter(MessagePayload.class::isInstance)
                    .map(MessagePayload.class::cast)
                    .filter(m -> m.assistantMetadata() != null)
                    .flatMap(m -> m.message().contents().stream())
                    .filter(TextMessageContent.class::isInstance)
                    .toList());

            assertTrue(privateStore(tx).find(runId).isEmpty());
            assertTrue(tx.work().find(new WorkTarget(LocalTurnWorker.TYPE, runId)).isEmpty());
            return null;
          });
      assertEquals((long) connection.events.size(), connection.acked);
      scheduler.shutdownNow();
    }
    assertTrue(tested > 0);
  }

  @Test
  void compactedBatchRestoresTheUncompactedProjectionAfterReplay() {
    var store = resetStore();
    var environment = EnvironmentId.of(nextTestId());
    seedEnvironment(environment.value());
    Long run = nextTestId();
    var seed = seedLocalLaunch(store, environment, run);
    UUID node = UUID.randomUUID();
    var route = new Route(environment.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(environment, node, route.instance(), route.generation());
    var preparation = mock(PostgresqlLocalTurnJournal.Preparation.class);
    when(preparation.prepare(any(), any(), any(), any(), any()))
        .thenAnswer(
            call ->
                new PostgresqlLocalTurnJournal.Prepared<>(
                    new PreparedPlan(
                        call.getArgument(1), new Input("fixture", List.of()), null, List.of()),
                    List.of()));
    when(preparation.authorizedReferences(any(), any())).thenReturn(true);
    var registry = new DriverRegistry(new FakeAgentDriver("builtin"));
    var realtime = new ArrayList<RealtimeEvent>();
    var journal =
        new PostgresqlLocalTurnJournal(store, node, realtime::add, preparation, () -> registry);
    var claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(LocalTurnWorker.TYPE, UUID.randomUUID(), Duration.ofMinutes(2), node)
                    .orElseThrow());
    journal.prepare(claim, route);
    var frames =
        """
        {"type":"session","seq":1,"nativeSessionId":"native","capabilities":{"answer":false,"approve":false,"steer":false,"stopJob":false}}
        {"type":"text","seq":2,"step":1,"text":"a"}
        {"type":"text","seq":3,"step":1,"text":"b"}
        {"type":"tool","seq":4,"step":1,"callId":"call","tool":"fixture","state":"ended","action":{"kind":"other"},"input":"{}","result":"ok"}
        {"type":"text","seq":5,"step":1,"text":"c"}
        {"type":"text","seq":6,"step":1,"text":"d"}
        {"type":"thinking","seq":7,"step":1,"text":"u"}
        {"type":"thinking","seq":8,"step":1,"text":"v"}
        {"type":"text","seq":9,"step":1,"text":""}
        {"type":"text","seq":10,"step":1,"text":"e"}
        {"type":"text","seq":11,"step":1,"text":"f"}
        {"type":"text","seq":11,"step":1,"text":"f"}
        {"type":"text","seq":12,"step":1,"text":"g"}
        {"type":"text","seq":13,"step":1,"text":"h"}
        {"type":"text","seq":15,"step":1,"text":"discard after gap"}
        {"type":"step","seq":16,"step":1,"continues":false}
        {"type":"text","seq":17,"step":2,"text":""}
        {"type":"step","seq":18,"step":2,"continues":false}
        {"type":"ended","seq":19,"outcome":{"kind":"completed"}}
        """
            .lines()
            .map(line -> "{\"streamEpoch\":\"e\"," + line.substring(1))
            .toList();
    var events = new RecordingConnection(route, run, frames).events;
    // The reference folds the same native frames without packing or database reloads.
    var reference = LocalStepCheckpoint.initial();
    var actions = new ArrayList<LocalStepAction>();
    var projector = new LocalStepProjector("claude");
    int start = 0;
    for (int end : List.of(11, 14, frames.size())) {
      for (var json : frames.subList(start, end)) {
        var projection = projector.apply(reference, LocalStepProtocol.decode(json));
        reference = projection.checkpoint();
        actions.addAll(projection.actions());
      }
      journal.commitEvents(claim, route, events.subList(start, end));
      if (end == 11) {
        var previousClaim = claim;
        assertTrue(store.<Boolean>transaction(tx -> tx.work().release(previousClaim)));
        UUID replacementNode = UUID.randomUUID();
        connectEnvironment(environment, replacementNode, route.instance(), route.generation());
        claim =
            store.transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            LocalTurnWorker.TYPE,
                            UUID.randomUUID(),
                            Duration.ofMinutes(2),
                            replacementNode)
                        .orElseThrow());
        journal =
            new PostgresqlLocalTurnJournal(
                store, replacementNode, realtime::add, preparation, () -> registry);
        assertEquals(end, journal.prepare(claim, route).cursor());
      }
      var row = store.readSnapshot(tx -> privateStore(tx).find(run).orElseThrow());
      var restored =
          LocalStepCheckpoint.fromJournal(
              HarnessJson.STRICT_DECIMAL.readTree(row.journal()),
              row.terminalStatus() != null,
              row.nativeSessionId());
      assertEquals(end, row.cursor());
      assertEquals(reference.lastSeq(), restored.lastSeq());
      assertEquals(reference.gapSeen(), restored.gapSeen());
      assertEquals(reference.ended(), restored.ended());
      assertEquals(LocalStepView.from(reference), LocalStepView.from(restored));
      if (end == 11 || end == 14) {
        var parts =
            restored.openStep().contents().ordered().stream()
                .map(LocalStepCheckpoint.Part::value)
                .toList();
        assertEquals(
            end == 11
                ? List.of("ab", "call", "cd", "uv", "", "ef")
                : List.of("ab", "call", "cd", "uv", "", "ef", "gh"),
            parts);
      }
      start = end;
    }
    var closed =
        actions.stream()
            .filter(LocalStepAction.CloseStep.class::isInstance)
            .map(LocalStepAction.CloseStep.class::cast)
            .toList();
    assertTrue(closed.getFirst().nativeStep().truncated());
    assertEquals(List.of(new TextMessageContent("")), closed.getLast().contents());
    var history =
        store.readSnapshot(
            tx -> {
              var thread = tx.threads().find(seed.threadId()).orElseThrow();
              return tx.entries().loadPath(thread.headEntryId()).entries().stream()
                  .map(Entry::payload)
                  .filter(MessagePayload.class::isInstance)
                  .map(MessagePayload.class::cast)
                  .filter(message -> message.assistantMetadata() != null)
                  .toList();
            });
    assertEquals(
        closed.stream().map(LocalStepAction.CloseStep::contents).toList(),
        history.stream().map(message -> message.message().contents()).toList());
    assertEquals(
        closed.stream().map(LocalStepAction.CloseStep::nativeStep).toList(),
        history.stream().map(message -> message.assistantMetadata().nativeStep()).toList());
    assertEquals(
        List.of(
            new ProviderStreamEvent.TextDelta("ab"),
            new ProviderStreamEvent.TextDelta("cd"),
            new ProviderStreamEvent.ThinkingDelta("uv"),
            new ProviderStreamEvent.TextDelta("ef"),
            new ProviderStreamEvent.TextDelta("fgh"),
            new ProviderStreamEvent.TextDelta("discard after gap"),
            new ProviderStreamEvent.TextDelta("")),
        realtime.stream()
            .filter(RealtimeEvent.ModelDelta.class::isInstance)
            .map(RealtimeEvent.ModelDelta.class::cast)
            .map(RealtimeEvent.ModelDelta::delta)
            .toList());
    assertEquals(
        List.of(4L, 5L, 7L),
        realtime.stream()
            .filter(RealtimeEvent.ModelCheckpoint.class::isInstance)
            .map(RealtimeEvent.ModelCheckpoint.class::cast)
            .map(RealtimeEvent.ModelCheckpoint::sequence)
            .toList());
  }

  @Test
  void exitAndProtocolErrorsPreserveHistoryAndRequestNativeAbort() {
    for (boolean invalid : List.of(false, true)) {
      var store = resetStore();
      var environment = EnvironmentId.of(nextTestId());
      seedEnvironment(environment.value());
      Long run = nextTestId();
      var seed = seedLocalLaunch(store, environment, run);
      UUID node = UUID.randomUUID();
      var route = new Route(environment.value(), UUID.randomUUID(), UUID.randomUUID());
      connectEnvironment(environment, node, route.instance(), route.generation());
      var preparation = mock(PostgresqlLocalTurnJournal.Preparation.class);
      when(preparation.prepare(any(), any(), any(), any(), any()))
          .thenAnswer(
              call ->
                  new PostgresqlLocalTurnJournal.Prepared<>(
                      new PreparedPlan(
                          call.getArgument(1), new Input("fixture", List.of()), null, List.of()),
                      List.of()));
      when(preparation.authorizedReferences(any(), any())).thenReturn(true);
      var journal =
          new PostgresqlLocalTurnJournal(
              store,
              node,
              ignored -> {},
              preparation,
              () -> new DriverRegistry(new FakeAgentDriver("builtin")));
      var claim =
          store.transaction(
              tx ->
                  tx.work()
                      .claimNext(
                          LocalTurnWorker.TYPE, UUID.randomUUID(), Duration.ofMinutes(2), node)
                      .orElseThrow());
      journal.prepare(claim, route);
      var session =
          "{\"type\":\"session\",\"streamEpoch\":\"e\",\"seq\":1,\"nativeSessionId\":\"native\",\"capabilities\":{\"answer\":false,\"approve\":false,\"steer\":false,\"stopJob\":false}}";
      journal.commitEvents(
          claim,
          route,
          List.of(
              new Event(run, "e", 1, EventKind.RECORD, session, false),
              new Event(
                  run,
                  "e",
                  2,
                  invalid ? EventKind.RECORD : EventKind.EXIT,
                  invalid ? "{\"type\":\"unknown\",\"streamEpoch\":\"e\",\"seq\":2}" : null,
                  !invalid)));
      store.readSnapshot(
          tx -> {
            var ended = privateStore(tx).find(run).orElseThrow();
            assertEquals("FAILED", ended.terminalStatus());
            var entries =
                tx.entries()
                    .loadPath(tx.threads().find(seed.threadId()).orElseThrow().headEntryId())
                    .entries();
            assertTrue(
                entries.stream()
                    .noneMatch(
                        e ->
                            e.payload() instanceof TurnStartPayload
                                || e.payload() instanceof TurnEndPayload));
            var terminal = (NativeTerminalPayload) entries.getLast().payload();
            assertEquals(
                invalid ? "LOCAL_PROTOCOL_ERROR" : "RUNTIME_EXITED", terminal.error().code());
            assertEquals(
                invalid,
                HarnessJson.STRICT_DECIMAL
                    .readTree(ended.journal())
                    .path("abortNative")
                    .asBoolean());
            return null;
          });
      if (invalid) {
        assertTrue(journal.prepare(claim, route).abort());
        var connection = mock(Connection.class);
        when(connection.route()).thenReturn(route);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
          when(connection.exchange(any(), any(), any(), any()))
              .thenReturn(
                  new Snapshot(
                      State.RUNNING,
                      History.COMPLETE,
                      "e",
                      2,
                      2,
                      "",
                      "",
                      "",
                      null,
                      false,
                      NoStart.UNSPECIFIED));
          new LocalTurnWorker(
                  store,
                  ignored -> Optional.of(connection),
                  journal,
                  () -> new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10)),
                  scheduler,
                  Runnable::run)
              .accept(claim);
          verify(connection).exchange(any(), any(), any(), isA(Abort.class));
        } catch (IOException | InterruptedException exception) {
          throw new AssertionError(exception);
        } finally {
          scheduler.shutdownNow();
        }
      }
    }
  }

  @Test
  void steerReceiptsNeverMaterializeOrApplyInputsEvenIfInputWasAlreadyApplied() {
    for (boolean applied : List.of(false, true)) {
      var store = resetStore();
      var environment = EnvironmentId.of(nextTestId());
      seedEnvironment(environment.value());
      Long runId = nextTestId();
      var seed = seedLocalTurn(store, environment, runId);
      UUID node = UUID.randomUUID();
      var route = new Route(environment.value(), UUID.randomUUID(), UUID.randomUUID());
      connectEnvironment(environment, node, route.instance(), route.generation());
      var preparation = mock(PostgresqlLocalTurnJournal.Preparation.class);
      var journal =
          new PostgresqlLocalTurnJournal(
              store,
              node,
              ignored -> {},
              preparation,
              () -> new DriverRegistry(new FakeAgentDriver("local")));
      store.transaction(
          tx -> {
            tx.threads().lock(seed.threadId()).orElseThrow();
            tx.work().request(new WorkTarget(LocalTurnWorker.TYPE, runId), environment);
            return null;
          });
      ClaimedWork claim =
          store.transaction(
              tx ->
                  tx.work()
                      .claimNext(
                          LocalTurnWorker.TYPE, UUID.randomUUID(), Duration.ofMinutes(2), node)
                      .orElseThrow());
      final Long[] head = new Long[1];
      store.transaction(
          tx -> {
            var thread = tx.threads().lock(seed.threadId()).orElseThrow();
            head[0] = thread.headEntryId();
            var run = privateStore(tx).find(runId).orElseThrow();
            tx.commands()
                .insert(
                    List.of(
                        new ThreadCommand(
                            thread.id(),
                            1,
                            new UserMessageCommandPayload(
                                ((MessagePayload) userMessagePayload()).message()),
                            UUID.randomUUID(),
                            "0".repeat(64),
                            null,
                            null,
                            null,
                            tx.now())));
            tx.commands().loadQueued(thread.id());
            if (applied) {
              tx.commands()
                  .update(
                      List.of(
                          tx.commands()
                              .find(thread.id(), 1)
                              .orElseThrow()
                              .markApplied(run.launchEntryId())));
            }
            privateStore(tx).lock(runId).orElseThrow();
            privateStore(tx).authorize(runId, route.instance(), route.generation());
            var data = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(run.journal());
            data.put("pendingSteer", "steer:1");
            privateStore(tx).journal(runId, data.toString());
            return null;
          });
      assertTrue(
          journal.recordSteer(
              claim,
              route,
              new LocalTurnWorker.Steer("steer:1", null, false),
              new Snapshot(
                  State.RUNNING,
                  History.COMPLETE,
                  "e",
                  0,
                  0,
                  "",
                  "{\"kind\":\"accepted\"}",
                  "",
                  null,
                  false,
                  NoStart.UNSPECIFIED)));
      store.transaction(
          tx -> {
            assertEquals(head[0], tx.threads().find(seed.threadId()).orElseThrow().headEntryId());
            var command = tx.commands().find(seed.threadId(), 1).orElseThrow();
            assertEquals(applied, command.appliedEntryId() != null);
            assertEquals(
                "DELIVERED",
                HarnessJson.STRICT_DECIMAL
                    .readTree(privateStore(tx).find(runId).orElseThrow().journal())
                    .path("steerReceipts")
                    .path("steer:1")
                    .asString());
            return null;
          });
    }
  }

  @Test
  void stopsOpenAndWaitingNativeRunsThroughTheSameHistoryWriter() throws Exception {
    var recorded =
        HarnessJson.STRICT_DECIMAL
            .readTree(
                Files.readString(
                    Path.of(
                        "../../harness/agent-local/src/test/resources/bridge-scenarios/scenarios.json")))
            .path("scenarios")
            .get(0)
            .path("frames");
    for (boolean waiting : List.of(false, true)) {
      var store = resetStore();
      var environment = EnvironmentId.of(nextTestId());
      seedEnvironment(environment.value());
      Long runId = nextTestId();
      var seed = seedLocalTurn(store, environment, runId);
      var actions = new ArrayList<LocalStepAction>();
      var checkpoint = LocalStepCheckpoint.initial();
      var projector = new LocalStepProjector("claude");
      for (var packed : recorded) {
        var frame = LocalStepProtocol.decode(packed.toString());
        var projection = projector.apply(checkpoint, frame);
        checkpoint = projection.checkpoint();
        actions.addAll(projection.actions());
        if (waiting
            ? frame instanceof LocalStepFrame.Waiting
            : frame instanceof LocalStepFrame.Tool tool && tool.state().equals("started")) {
          break;
        }
      }
      assertEquals(waiting, checkpoint.waiting());
      assertFalse(checkpoint.ended());
      var frozen = checkpoint;
      var driver = new LocalAgentDriver(mock(LocalTurnWorker.class));
      UUID request = UUID.randomUUID();
      store.transaction(
          tx -> {
            var thread = tx.threads().lock(seed.threadId()).orElseThrow();
            tx.commands().loadQueued(thread.id());
            var run = privateStore(tx).lock(runId).orElseThrow();
            var data = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(run.journal());
            var written =
                new LocalHistoryWriter()
                    .write(
                        tx,
                        run,
                        thread,
                        actions,
                        ignored -> {
                          throw new AssertionError();
                        },
                        null,
                        TurnEndReason.USER_STOP,
                        data);
            thread = written.thread();
            frozen.writeTo(data);
            privateStore(tx).journal(runId, data.toString());
            if (frozen.nativeSession() != null) {
              setNativeSessionId(tx, runId, frozen.nativeSession().nativeSessionId());
            }
            var path = tx.entries().loadPath(thread.headEntryId());
            var reason = waiting ? TurnEndReason.ACCESS_REVOKED : TurnEndReason.USER_STOP;
            driver.stop(thread, path, null, DriverCommits.of(tx, "local"), request, reason);
            var ended = privateStore(tx).find(runId).orElseThrow();
            assertEquals("CANCELLED", ended.terminalStatus());
            assertTrue(
                HarnessJson.STRICT_DECIMAL.readTree(ended.journal()).path("stop").asBoolean());
            var endedJournal = HarnessJson.STRICT_DECIMAL.readTree(ended.journal());
            assertTrue(endedJournal.path("checkpoint").isObject());
            assertFalse(endedJournal.has("waiting"));
            assertTrue(
                LocalStepCheckpoint.fromJournal(
                        endedJournal, ended.terminalStatus() != null, ended.nativeSessionId())
                    .ended());
            var current =
                tx.entries().loadPath(tx.threads().find(thread.id()).orElseThrow().headEntryId());
            assertTrue(current.openTurnStart().isEmpty());
            if (!waiting) {
              var end = (TurnEndPayload) current.entries().getLast().payload();
              assertEquals(TurnEndOutcome.STOPPED, end.outcome());
              assertEquals(reason, end.reason());
              assertTrue(
                  current.entries().stream()
                      .anyMatch(
                          entry ->
                              entry.payload() instanceof MessagePayload message
                                  && message.toolResultMetadata() != null
                                  && message.toolResultMetadata().status()
                                      == ToolResultStatus.CANCELLED));
            }
            return null;
          });
    }
  }

  @Test
  void waitingNativeRunRemainsAnAccountAndRevocationCandidateAfterItsStepCloses() {
    var store = resetStore();
    var environment = EnvironmentId.of(nextTestId());
    seedEnvironment(environment.value());
    Long runId = nextTestId();
    var seed = seedLocalTurn(store, environment, runId);
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(seed.threadId()).orElseThrow();
          var assistant = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      thread.sessionId(),
                      thread.headEntryId(),
                      assistantPayload(),
                      tx.now()));
          var end = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      thread.sessionId(),
                      assistant,
                      new TurnEndPayload(seed.start(), TurnEndOutcome.COMPLETED, false, null),
                      tx.now()));
          tx.threads().update(thread.advanceHead(end, tx.now()));
          privateStore(tx).lock(runId).orElseThrow();
          privateStore(tx).closeStep(runId, end);
          privateStore(tx)
              .journal(
                  runId, "{\"waiting\":true,\"checkpoint\":{\"waiting\":false},\"stop\":false}");
          return null;
        });
    var jdbc = jdbc();
    var client = JdbcClient.create(jdbc);
    var activeRoots = new LocalActiveRoots(client);
    assertTrue(
        notWaiting(client, activeRoots, seed.threadId()),
        "top-level waiting must not drive live waiting detection");
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          privateStore(tx).lock(runId).orElseThrow();
          var data =
              (ObjectNode)
                  HarnessJson.STRICT_DECIMAL.readTree(
                      privateStore(tx).find(runId).orElseThrow().journal());
          data.put("waiting", false);
          data.withObjectProperty("checkpoint").put("waiting", true);
          privateStore(tx).journal(runId, data.toString());
          return null;
        });
    assertFalse(notWaiting(client, activeRoots, seed.threadId()));
    jdbc.update(
        "update user_account set disabled_at = current_timestamp where id = ?", seed.actor());
    var drivers = List.of(new BuiltinActiveRoots(client), activeRoots);
    var liveJobs = new LiveJobThreads(drivers);
    var eligibility =
        new HarnessExecutionEligibility(
            client,
            EligibilityFixture.access(client, new AgentAccessQuery(client)),
            drivers,
            liveJobs);
    assertTrue(eligibility.pageAfter(Long.valueOf(0), 100).roots().contains(seed.threadId()));
    var selected =
        new HarnessRevocationQuery(client, liveJobs)
            .select(RevokedDependencies.account(seed.actor(), List.of()));
    assertTrue(selected.roots().contains(seed.threadId()));
  }

  private static boolean notWaiting(JdbcClient client, LocalActiveRoots roots, Long threadId) {
    return client.sql(roots.waitingThreadsSql()).query(Long.class).list().stream()
        .noneMatch(threadId::equals);
  }

  private static final class RecordingConnection implements Connection {
    final Route route;
    final List<Event> events = new ArrayList<>();
    final String epoch;
    int visible;
    long acked;

    RecordingConnection(Route route, Long run, List<String> frames) {
      this.route = route;
      epoch = HarnessJson.STRICT_DECIMAL.readTree(frames.getFirst()).path("streamEpoch").asString();
      for (String frame : frames) {
        var kind =
            HarnessJson.STRICT_DECIMAL.readTree(frame).path("type").asString().equals("ended")
                ? EventKind.TERMINAL
                : EventKind.RECORD;
        events.add(new Event(run, epoch, events.size() + 1L, kind, frame, false));
      }
      events.add(new Event(run, epoch, events.size() + 1L, EventKind.EXIT, null, true));
    }

    @Override
    public Route route() {
      return route;
    }

    @Override
    public Snapshot exchange(Long run, String request, Long execution, Control control) {
      return new Snapshot(
          State.RUNNING,
          History.COMPLETE,
          epoch,
          acked,
          visible,
          "",
          "",
          "",
          null,
          false,
          NoStart.UNSPECIFIED);
    }

    @Override
    public LocalTurnGateway.Stream subscribe(Long run, Long execution, String epoch, long cursor) {
      return new LocalTurnGateway.Stream() {
        int next = (int) cursor;

        @Override
        public Event read() {
          return events.get(next++);
        }

        @Override
        public void acknowledge(long cursor) {
          acked = cursor;
        }

        @Override
        public void finish() {}

        @Override
        public void close() {}
      };
    }
  }
}
