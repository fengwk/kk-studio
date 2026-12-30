package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.harness.local.LocalStepCheckpoint.initial;
import static fun.fengwk.kkstudio.harness.local.LocalStepProtocol.decode;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.privateStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalLaunch;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.NativeStepMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.builtin.model.ModelRequestMaterializer;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalHistoryWriter;
import fun.fengwk.kkstudio.harness.local.LocalStepAction;
import fun.fengwk.kkstudio.harness.local.LocalStepAction.OpenStep;
import fun.fengwk.kkstudio.harness.local.LocalStepAction.Opening.SteerInputs;
import fun.fengwk.kkstudio.harness.local.LocalStepFrame;
import fun.fengwk.kkstudio.harness.local.LocalStepProjector;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;
import fun.fengwk.kkstudio.platform.harness.thread.query.UsageCostProjectionService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

class LocalHistoryWriterPostgresqlTest {
  @Test
  void writesAllRecordedScenariosInRandomBatches() throws Exception {
    var resource =
        Path.of("../../harness/agent-local/src/test/resources/bridge-scenarios/scenarios.json");
    var scenarios =
        HarnessJson.STRICT_DECIMAL.readTree(Files.readString(resource)).path("scenarios");
    assertEquals(17, scenarios.size());
    for (var scenario : scenarios) {
      var store = resetStore();
      Long runId = nextTestId();
      var env = EnvironmentId.of(nextTestId());
      seedEnvironment(env.value());
      var seed = seedLocalTurn(store, env, runId);
      var projector = new LocalStepProjector(scenario.path("runtime").asString());
      var checkpoint = initial();
      var actions = new ArrayList<LocalStepAction>();
      for (var packed : scenario.path("frames")) {
        var frame = (ObjectNode) packed.deepCopy();
        if (frame.has("textRepeat")) {
          var repeat = frame.remove("textRepeat");
          frame.put("text", repeat.path("value").asString().repeat(repeat.path("count").asInt()));
        }
        var projection = projector.apply(checkpoint, decode(frame.toString()));
        checkpoint = projection.checkpoint();
        actions.addAll(projection.actions());
      }
      var random = new Random(110);
      for (int offset = 0; offset < actions.size(); ) {
        int end = Math.min(actions.size(), offset + 1 + random.nextInt(5));
        var batch = List.copyOf(actions.subList(offset, end));
        Function<HarnessStore.Transaction, Void> write =
            tx -> {
              var thread = tx.threads().lock(seed.threadId()).orElseThrow();
              var commands = new HashMap<String, ThreadCommand>();
              long sequence = 0;
              for (var action : batch) {
                if (action instanceof OpenStep open
                    && open.opening() instanceof SteerInputs steer) {
                  for (String request : steer.requestIds()) {
                    var command =
                        new ThreadCommand(
                            thread.id(),
                            ++sequence,
                            new UserMessageCommandPayload(
                                ((MessagePayload) userMessagePayload()).message()),
                            UUID.randomUUID(),
                            "0".repeat(64),
                            null,
                            null,
                            null,
                            tx.now());
                    tx.commands().insert(List.of(command));
                    commands.put(request, command);
                  }
                }
              }
              tx.commands().loadQueued(thread.id());
              var run = privateStore(tx).lock(runId).orElseThrow();
              var journal = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(run.journal());
              new LocalHistoryWriter()
                  .write(
                      tx,
                      run,
                      thread,
                      batch,
                      commands::get,
                      UUID.randomUUID(),
                      TurnEndReason.USER_STOP,
                      journal);
              privateStore(tx).journal(runId, journal.toString());
              for (var command : commands.values()) {
                var applied = tx.commands().find(thread.id(), command.sequence()).orElseThrow();
                assertTrue(
                    tx.entries().find(applied.appliedEntryId()).orElseThrow().payload()
                        instanceof TurnStartPayload);
              }

              return null;
            };
        assertThrows(
            IllegalStateException.class,
            () ->
                store.transaction(
                    tx -> {
                      write.apply(tx);
                      throw new IllegalStateException("rollback projected batch");
                    }));
        store.transaction(write);
        offset = end;
      }
      store.readSnapshot(
          tx -> {
            var run = privateStore(tx).find(runId).orElseThrow();
            var journal = HarnessJson.STRICT_DECIMAL.readTree(run.journal());
            var thread = tx.threads().find(seed.threadId()).orElseThrow();
            var path = tx.entries().loadPath(thread.headEntryId());
            assertNotNull(path);
            var expectedCloses =
                actions.stream()
                    .filter(LocalStepAction.CloseStep.class::isInstance)
                    .map(LocalStepAction.CloseStep.class::cast)
                    .toList();
            var assistants =
                path.entries().stream()
                    .map(Entry::payload)
                    .filter(MessagePayload.class::isInstance)
                    .map(MessagePayload.class::cast)
                    .filter(m -> m.assistantMetadata() != null)
                    .toList();
            var expectedAssistants =
                expectedCloses.stream()
                    .filter(c -> c.outcome() != LocalStepAction.StepOutcome.FAILED)
                    .toList();
            assertEquals(expectedAssistants.size(), assistants.size());
            for (int i = 0; i < assistants.size(); i++) {
              assertEquals(
                  expectedAssistants.get(i).contents(), assistants.get(i).message().contents());
              assertEquals(
                  expectedAssistants.get(i).usage(), assistants.get(i).assistantMetadata().usage());
              assertEquals(
                  expectedAssistants.get(i).nativeStep(),
                  assistants.get(i).assistantMetadata().nativeStep());
            }

            var expectedTools = expectedCloses.stream().flatMap(c -> c.results().stream()).toList();
            var tools =
                path.entries().stream()
                    .map(Entry::payload)
                    .filter(MessagePayload.class::isInstance)
                    .map(MessagePayload.class::cast)
                    .filter(m -> m.toolResultMetadata() != null)
                    .toList();
            assertEquals(expectedTools.size(), tools.size());
            for (int i = 0; i < tools.size(); i++) {
              var expected = expectedTools.get(i);
              var tool = tools.get(i);
              var storedId =
                  journal
                      .path("toolResultIds")
                      .path(expected.sequence() + ":" + expected.streamEpoch())
                      .path(expected.content().toolCallId());
              assertEquals(
                  tool.toolResultMetadata().invocationId().toString(), storedId.stringValue());
              assertEquals(expected.status(), tool.toolResultMetadata().status());
              assertEquals(List.of(expected.content()), tool.message().contents());
            }
            var receipts =
                path.entries().stream()
                    .map(Entry::payload)
                    .filter(NotificationPayload.class::isInstance)
                    .map(NotificationPayload.class::cast)
                    .toList();
            assertEquals(
                actions.stream()
                    .filter(LocalStepAction.WriteReceipt.class::isInstance)
                    .map(LocalStepAction.WriteReceipt.class::cast)
                    .map(LocalStepAction.WriteReceipt::receipt)
                    .toList(),
                receipts.stream().map(NotificationPayload::job).toList());
            assertEquals(
                expectedCloses.size(),
                path.entries().stream().filter(e -> e.payload() instanceof TurnEndPayload).count());
            assertEquals(run.lastTurnEndEntryId(), run.terminalEntryId());
            assertEquals(path.entries().getLast().id(), thread.headEntryId());
            assertNotNull(run.terminalStatus());
            var costs =
                new UsageCostProjectionService(
                        mock(ModelRepository.class), mock(ModelRuntimeConfigParser.class))
                    .project(
                        new EntrySlice(null, path.entries()),
                        tx.entries().loadCurrent(thread.headEntryId()));
            for (var entry : path.entries()) {
              var dto =
                  HarnessRuntimeResponseMapper.toEntryDto(
                      entry, costs.get(entry.id()), HarnessResponseCatalog.Lookup.empty());
              if (entry.payload() instanceof MessagePayload toolMessage
                  && toolMessage.toolResultMetadata() != null) {
                var content =
                    (ToolResultMessageContent) toolMessage.message().contents().getFirst();
                var projected = dto.getPayload().path("message").path("contents").get(0);
                assertEquals(content.toolName(), projected.path("toolName").asString());
                assertEquals("native", projected.path("rendererKey").asString());
                assertEquals(content.detailsJson(), projected.path("detailsJson").asString());
              }
              if (entry.payload() instanceof MessagePayload message
                  && message.assistantMetadata() != null) {
                var nativeStep = message.assistantMetadata().nativeStep();
                if (nativeStep != null && nativeStep.costAmount() != null) {
                  assertNotNull(dto.getUsageCost());
                  assertTrue(dto.getUsageCost().isEstimated());
                  assertEquals(
                      nativeStep.costAmount().toPlainString(), dto.getUsageCost().getAmount());
                }
              }
            }
            var nextEntries = new ArrayList<>(path.entries());
            var first =
                (TurnStartPayload) tx.entries().find(run.launchEntryId()).orElseThrow().payload();
            nextEntries.add(
                new Entry(
                    nextTestId(),
                    run.sessionId(),
                    thread.headEntryId(),
                    new TurnStartPayload(
                        TurnStartReason.CONTINUATION, first.settings(), thread.id()),
                    tx.now()));
            var spec =
                new ModelRequestSpec(
                    ProviderType.OPENAI,
                    new ModelDescriptor(
                        91L,
                        92L,
                        "model",
                        Set.of(ModelInputModality.TEXT),
                        true,
                        false,
                        false,
                        false),
                    new ModelVariant("default", null, PromptCacheRetention.NONE, null),
                    1024,
                    List.of(),
                    List.of(),
                    null,
                    Map.of("system", "Continue the conversation."),
                    ImageInputTier.ORIGINAL);
            assertFalse(
                new ModelRequestMaterializer()
                    .materialize(new EntryPath(nextEntries), spec)
                    .messages()
                    .isEmpty());

            return null;
          });
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"completed", "aborted", "failed", "handled"})
  void finishesWithoutAnyNativeStep(String kind) {
    for (boolean requested : List.of(false, true)) {
      var store = resetStore();
      var env = EnvironmentId.of(nextTestId());
      seedEnvironment(env.value());
      Long runId = nextTestId();
      var seed = seedLocalLaunch(store, env, runId);
      UUID close = requested ? UUID.randomUUID() : null;
      store.transaction(
          tx -> {
            var thread = tx.threads().lock(seed.threadId()).orElseThrow();
            var run = privateStore(tx).lock(runId).orElseThrow();
            var result =
                new LocalHistoryWriter()
                    .write(
                        tx,
                        run,
                        thread,
                        new LocalStepProjector("claude")
                            .terminate(
                                initial(),
                                new LocalStepFrame.Outcome(
                                    kind, "NATIVE_REJECTED", "Native failure"))
                            .actions(),
                        request -> {
                          throw new AssertionError(request);
                        },
                        close,
                        TurnEndReason.USER_STOP,
                        HarnessJson.STRICT_DECIMAL.createObjectNode());
            assertEquals(thread.version() + 1, result.thread().version());
            var path = tx.entries().loadPath(result.thread().headEntryId());
            assertTrue(
                path.entries().stream()
                    .noneMatch(
                        e ->
                            e.payload() instanceof TurnStartPayload
                                || e.payload() instanceof TurnEndPayload));
            var last = path.entries().getLast();
            var terminal = (NativeTerminalPayload) last.payload();
            String expectedStatus =
                kind.equals("completed")
                    ? "SUCCEEDED"
                    : kind.equals("aborted") ? "CANCELLED" : "FAILED";
            assertEquals(NativeTerminalStatus.valueOf(expectedStatus), terminal.status());
            var runRow = privateStore(tx).find(runId).orElseThrow();
            assertEquals(expectedStatus, runRow.terminalStatus());
            assertEquals(last.id(), runRow.terminalEntryId());
            assertNull(runRow.lastTurnEndEntryId());
            if (expectedStatus.equals("FAILED")) {
              assertEquals(
                  kind.equals("handled") ? "LOCAL_INPUT_HANDLED" : "NATIVE_REJECTED",
                  terminal.error().code());
              assertFalse(terminal.error().message().isBlank());
            } else {
              assertNull(terminal.error());
            }
            return null;
          });
    }
  }

  @Test
  void recordsCompactionWithinAndBetweenStepsAndPreservesGapMarkers() {
    var store = resetStore();
    var env = EnvironmentId.of(nextTestId());
    seedEnvironment(env.value());
    Long runId = nextTestId();
    var seed = seedLocalTurn(store, env, runId);
    var nativeStep =
        new NativeStepMetadata("pi", "model", null, null, null, null, null, true, true);
    var compact =
        new LocalStepAction.WriteCompaction(
            new LocalStepFrame.Compaction("epoch", 1, "auto", 100L, 50L, 10L));
    var actions =
        List.<LocalStepAction>of(
            new LocalStepAction.OpenStep(new LocalStepAction.Opening.InitialInput()),
            compact,
            new LocalStepAction.CloseStep(
                List.of(new TextMessageContent("partial")),
                List.of(),
                null,
                nativeStep,
                null,
                null,
                false,
                LocalStepAction.StepOutcome.COMPLETED,
                null,
                null),
            compact,
            new LocalStepAction.Finish(new LocalStepFrame.Outcome("completed", null, null)));
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(seed.threadId()).orElseThrow();
          var run = privateStore(tx).lock(runId).orElseThrow();
          var result =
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
                      null,
                      HarnessJson.STRICT_DECIMAL.createObjectNode());
          var path = tx.entries().loadPath(result.thread().headEntryId());
          assertEquals(
              2,
              path.entries().stream()
                  .filter(e -> e.payload() instanceof NativeCompactionPayload)
                  .count());
          var assistant =
              path.entries().stream()
                  .map(Entry::payload)
                  .filter(MessagePayload.class::isInstance)
                  .map(MessagePayload.class::cast)
                  .filter(m -> m.assistantMetadata() != null)
                  .findFirst()
                  .orElseThrow();
          assertEquals(nativeStep, assistant.assistantMetadata().nativeStep());
          assertNull(assistant.assistantMetadata().usage());
          assertEquals(thread.version() + 1, result.thread().version());
          return null;
        });
  }

  @Test
  void recordsUnansweredLocalInputAsAnErrorStep() {
    var store = resetStore();
    var env = EnvironmentId.of(nextTestId());
    seedEnvironment(env.value());
    Long runId = nextTestId();
    var seed = seedLocalTurn(store, env, runId);
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(seed.threadId()).orElseThrow();
          var run = privateStore(tx).lock(runId).orElseThrow();
          var result =
              new LocalHistoryWriter()
                  .write(
                      tx,
                      run,
                      thread,
                      List.of(
                          new LocalStepAction.CloseStep(
                              List.of(),
                              List.of(),
                              null,
                              null,
                              null,
                              null,
                              false,
                              LocalStepAction.StepOutcome.FAILED,
                              "LOCAL_INPUT_UNANSWERED",
                              "Input was not answered."),
                          new LocalStepAction.Finish(
                              new LocalStepFrame.Outcome("handled", null, null))),
                      request -> {
                        throw new AssertionError(request);
                      },
                      null,
                      null,
                      HarnessJson.STRICT_DECIMAL.createObjectNode());
          var entries = tx.entries().loadPath(result.thread().headEntryId()).entries();
          var error =
              entries.stream()
                  .map(Entry::payload)
                  .filter(AssistantErrorPayload.class::isInstance)
                  .map(AssistantErrorPayload.class::cast)
                  .findFirst()
                  .orElseThrow();
          assertEquals("LOCAL_INPUT_UNANSWERED", error.error().code());
          assertEquals("FAILED", privateStore(tx).find(runId).orElseThrow().terminalStatus());
          return null;
        });
  }
}
