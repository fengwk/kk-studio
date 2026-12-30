package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.Fixture;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.NOW;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.admittedIdentity;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.claimLosingStore;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.claimThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.command;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.environmentBinding;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.insertAssistantPayload;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.insertAssistantWithCalls;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.model;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.path;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.plainRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.requestThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.requestWithBindings;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedCommand;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedCommandWithIdentity;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedModelInvocation;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedOpenInputTurn;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedReadyToolInvocation;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedSucceededToolPhase;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedToolChain;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedToolInvocation;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.succeedToolWith;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.successResponse;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.thread;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.tool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.tooledRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.toolsByAssistant;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.transitionModel;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.transitionTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.work;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.history.BuiltinHistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayAffinity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.execution.TestExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.driver.ToolOutcomeAppender;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * ThreadProcessor Tool sibling batch：每个 claim 恰执行一个动作的原子 callIndex 回写、错误 payload、blocker 与不变量违反回滚。
 */
class ThreadProcessorToolBatchTest extends ThreadProcessorTestBase {

  /** 同文件只预派发首项；结束事务中的 THREAD wake 在下次 claim 中派发后继。 */
  @Test
  void sameFileEditsDispatchInOrderAndOtherFilesDispatchImmediately() {
    Fixture fixture = fixture();
    MutationBatch batch =
        seedMutationBatch(fixture, List.of("/a/b", "/a/./b", "/a/x/../b", "/other"));
    List<Long> invocationIds = batch.invocationIds();

    requestThreadWork(fixture.store, batch.threadId());
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(batch.threadId()));
    assertNotNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, invocationIds.get(0))));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, invocationIds.get(1))));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, invocationIds.get(2))));
    assertNotNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, invocationIds.get(3))));

    // The preceding call's terminal state and durable THREAD wake commit together.
    fixture.store.transaction(
        tx -> {
          tx.threads().lock(batch.threadId());
          ToolInvocation first = tx.tools().lock(invocationIds.get(0)).orElseThrow();
          first = first.markApprovalNotRequired(NOW);
          tx.tools().update(List.of(first));
          first = first.markRunning(NOW);
          tx.tools().update(List.of(first));
          first =
              first.succeed(
                  new ToolResult("call-1", List.of(new TextResultContent("done")), false, "{}"),
                  NOW);
          tx.tools().update(List.of(first));
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, batch.threadId()));
          return null;
        });
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(batch.threadId()));
    assertNotNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, invocationIds.get(1))));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, invocationIds.get(2))));
  }

  /** 第二次 preflight 在第一次写入及其 THREAD wake 后发生，预览读取到新文件内容。 */
  @Test
  void successorEditPreflightObservesPreviousWrite() throws InterruptedException {
    Fixture fixture = fixture();
    MutationBatch batch = seedMutationBatch(fixture, List.of("/a/file", "/a/./file"));
    Long firstId = batch.invocationIds().getFirst();
    Long secondId = batch.invocationIds().get(1);
    requestThreadWork(fixture.store, batch.threadId());
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(batch.threadId()));

    AtomicReference<String> fileContents = new AtomicReference<>("before");
    ToolProcessorTestSupport.FakeToolGateway gateway =
        new ToolProcessorTestSupport.FakeToolGateway();
    gateway.queuePreflightAllow();
    gateway.queueRun(
        progress -> {
          fileContents.set("after first write");
          return ToolProcessorTestSupport.succeeded("call-1");
        });
    var scheduler = ToolProcessorTestSupport.newScheduler();
    try (ToolProcessor processor =
        new ToolProcessor(
            fixture.store,
            gateway,
            new ToolProcessorTestSupport.RecordingSink(),
            new ToolProcessorConfig(
                ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                () -> ToolProcessorTestSupport.NO_RETRY,
                ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                ToolProcessorTestSupport.REATTACH_WINDOW),
            fixture.clock,
            scheduler,
            Runnable::run,
            ToolProcessorTestSupport.testLifecycle(fixture.store, fixture.clock),
            TestExecutionExitConfirmer.create(fixture.store, fixture.clock),
            ToolProcessorTestSupport.STABLE_MATERIALIZER,
            BuiltinTestTransactions.builtinRegistry(),
            (identity, request) -> Optional.empty())) {
      assertEquals(
          ProcessResult.STARTED,
          processor.process(ToolProcessorTestSupport.claim(fixture.store, firstId, NOW)));
      ToolProcessorTestSupport.awaitTrue(
          () -> tool(fixture.store, firstId).status() == ToolInvocationStatus.SUCCEEDED,
          Duration.ofSeconds(5));
      // ToolExecution's successful terminal transaction creates the durable THREAD wake.
      assertNotNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, batch.threadId())));
      assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(batch.threadId()));
      assertNotNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, secondId)));

      gateway.queuePreflightAsk("review");
      AtomicReference<String> previewObservedContents = new AtomicReference<>();
      gateway.preflightHook = ignored -> previewObservedContents.set(fileContents.get());
      assertEquals(
          ProcessResult.TERMINATED,
          processor.process(ToolProcessorTestSupport.claim(fixture.store, secondId, NOW)));
      assertEquals(2, gateway.preflightCallsCount);
      assertEquals("after first write", previewObservedContents.get());
    } finally {
      scheduler.shutdownNow();
    }
  }

  /** 每种终态都释放同键后继；拒绝按 FAILED 处理，唤醒检查不会卡住该文件队列。 */
  @Test
  void everyTerminalOutcomeReleasesTheNextSameFileMutation() {
    for (MutationOutcome outcome : MutationOutcome.values()) {
      Fixture fixture = fixture();
      MutationBatch batch = seedMutationBatch(fixture, List.of("/a/file", "/a/./file"));
      Long firstId = batch.invocationIds().getFirst();
      switch (outcome) {
        case SUCCESS -> {
          transitionTool(fixture.store, firstId, tool -> tool.markApprovalNotRequired(NOW));
          transitionTool(fixture.store, firstId, tool -> tool.markRunning(NOW));
          transitionTool(
              fixture.store,
              firstId,
              tool ->
                  tool.succeed(
                      new ToolResult("call-1", List.of(new TextResultContent("done")), false, "{}"),
                      NOW));
        }
        case FAILURE -> {
          transitionTool(fixture.store, firstId, tool -> tool.markApprovalNotRequired(NOW));
          transitionTool(fixture.store, firstId, tool -> tool.markRunning(NOW));
          transitionTool(
              fixture.store,
              firstId,
              tool -> tool.fail(new ToolInvocationError("FAILED", "failed"), NOW));
        }
        case REJECTION -> {
          transitionTool(fixture.store, firstId, tool -> tool.requestApproval("review", null, NOW));
          transitionTool(
              fixture.store,
              firstId,
              tool ->
                  tool.decideApproval(
                      ToolApprovalDecision.DENIED,
                      UUID.randomUUID(),
                      id(2201),
                      "rejected",
                      NOW,
                      NOW));
        }
        case CANCELLATION -> transitionTool(
            fixture.store,
            firstId,
            tool -> tool.cancel(new ToolInvocationError("CANCELLED", "stopped"), NOW));
      }

      requestThreadWork(fixture.store, batch.threadId());
      assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(batch.threadId()));
      assertNotNull(
          work(fixture.store, new WorkTarget(WorkTargetType.TOOL, batch.invocationIds().get(1))),
          outcome.toString());
    }
  }

  /** Stop 在同文件后继仍排队时取消所有调用；没有为排队项留下 TOOL Work。 */
  @Test
  void stopCancelsQueuedSameFileMutationsWithoutLeavingWorkRows() {
    Fixture fixture = fixture();
    MutationBatch batch =
        seedMutationBatch(fixture, List.of("/a/file", "/a/file", "/a/file", "/other"));
    requestThreadWork(fixture.store, batch.threadId());
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(batch.threadId()));
    assertNull(
        work(fixture.store, new WorkTarget(WorkTargetType.TOOL, batch.invocationIds().get(1))));
    assertNull(
        work(fixture.store, new WorkTarget(WorkTargetType.TOOL, batch.invocationIds().get(2))));

    fixture.runtime.stopTurn(
        TurnControlCommands.stop(
            fixture.runtime,
            new StopCommand(
                batch.threadId(),
                UUID.randomUUID(),
                thread(fixture.store, batch.threadId()).version())));

    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, batch.threadId())));
    for (Long invocationId : batch.invocationIds()) {
      assertNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, invocationId)));
      assertTrue(fixture.store.transaction(tx -> tx.tools().find(invocationId)).isEmpty());
    }
  }

  /** 全部 terminal 的 sibling batch：一个 claim 完成 apply，下一 claim 才做 continuation。 */
  @Test
  void toolSiblingBatchAppliesAtomicallyInOrdinalOrderThenStartsContinuation() {
    Fixture fixture = fixture();
    var chain =
        seedToolChain(
            fixture.store,
            List.of("call-1", "call-2"),
            ModelInvocationStatus.SUCCEEDED,
            List.of(ToolInvocationStatus.SUCCEEDED, ToolInvocationStatus.SUCCEEDED));
    requestThreadWork(fixture.store, chain.turn().threadId());
    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));
    long versionBeforeBatch = thread(fixture.store, chain.turn().threadId()).version();

    // claim1：Tool batch apply（TOOL0/TOOL1/TURN_END(COMPLETED, continueModel=true)），删除
    // children+parent，
    // 固定先请求 THREAD 再完成 claim。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(chain.turn().threadId()));
    EntryPath afterBatch = path(fixture.store, chain.turn().threadId());
    List<Entry> batchEntries = afterBatch.entries();
    assertEquals(7, batchEntries.size());
    // ROOT, TURN_START, USER, ASSISTANT, TOOL0, TOOL1, TURN_END
    assertEquals(chain.assistantEntryId(), batchEntries.get(3).id());
    MessagePayload tool0 = (MessagePayload) batchEntries.get(4).payload();
    MessagePayload tool1 = (MessagePayload) batchEntries.get(5).payload();
    assertEquals(AgentMessageRole.TOOL, tool0.message().role());
    ToolResultMessageContent result0 = (ToolResultMessageContent) tool0.message().contents().get(0);
    ToolResultMessageContent result1 = (ToolResultMessageContent) tool1.message().contents().get(0);
    assertEquals(0, tool0.toolResultMetadata().callIndex());
    assertEquals("call-1", result0.toolCallId());
    assertEquals(ToolResultStatus.SUCCEEDED, tool0.toolResultMetadata().status());
    assertEquals("tool ok", ((TextMessageContent) result0.contents().get(0)).text());
    assertEquals(1, tool1.toolResultMetadata().callIndex());
    assertEquals("call-2", result1.toolCallId());
    TurnEndPayload end = (TurnEndPayload) batchEntries.get(6).payload();
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertTrue(end.continueModel());
    assertEquals(
        batchEntries.get(6).id(), thread(fixture.store, chain.turn().threadId()).headEntryId());
    // 先请求 THREAD 再 complete：wake 保留，continuation 由下一 claim 执行。
    assertNotNull(
        work(fixture.store, new WorkTarget(WorkTargetType.THREAD, chain.turn().threadId())));
    // applyToolBatch 同事务删除全部 child ToolInvocation 行与 parent ModelInvocation 行。
    assertTrue(toolsByAssistant(fixture.store, chain.assistantEntryId()).isEmpty());
    assertNull(
        fixture
            .store
            .transaction(
                tx -> builtin(fixture.store, tx).findModelInvocation(chain.modelInvocationId()))
            .orElse(null));

    // claim2：下一 claim 才创建 continuation Model 并请求 MODEL Work（consumed 本 claim，THREAD 行被清除）。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(chain.turn().threadId()));
    EntryPath path = path(fixture.store, chain.turn().threadId());
    List<Entry> entries = path.entries();
    assertEquals(9, entries.size());
    TurnStartPayload continuation = (TurnStartPayload) entries.get(8).payload();
    assertEquals(TurnStartReason.CONTINUATION, continuation.reason());
    assertEquals(entries.get(8).id(), thread(fixture.store, chain.turn().threadId()).headEntryId());
    // Exactly two durable Thread transitions occur after the seeded tool transcript: batch and
    // continuation.
    assertEquals(versionBeforeBatch + 2, thread(fixture.store, chain.turn().threadId()).version());
    ModelInvocation continuationModel =
        inTx(
                fixture,
                tx ->
                    builtin(fixture.store, tx)
                        .findModelInvocationByTurn(chain.turn().threadId(), entries.get(8).id()))
            .orElseThrow();
    assertNotNull(
        work(fixture.store, new WorkTarget(BuiltinWorkType.MODEL, continuationModel.id())));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, chain.turn().threadId())));
  }

  /**
   * 测试意图：排队 USER 不得在 live TOOL 或 WAITING_APPROVAL 阶段被提前消费；只有 tool batch 终态先落盘， 下一安全 turn 边界才把它转成
   * INPUT。
   */
  @Test
  void queuedUserIsNotConsumedUntilToolBatchIsDurablyClosed() {
    Fixture fixture = fixture();
    var chain =
        seedToolChain(
            fixture.store,
            List.of("call-1"),
            ModelInvocationStatus.SUCCEEDED,
            List.of(ToolInvocationStatus.READY));
    UUID queued =
        seedCommand(
            fixture.store,
            chain.turn().threadId(),
            new UserMessageCommandPayload(userMessage("steer during tool")));
    ToolInvocation ready = tool(fixture.store, chain.toolInvocationIds().getFirst());
    fixture.store.transaction(
        tx -> {
          tx.tools().lock(ready.id());
          tx.tools().update(List.of(ready.requestApproval("needs approval", null, NOW)));
          return null;
        });
    requestThreadWork(fixture.store, chain.turn().threadId());

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(chain.turn().threadId()));
    assertEquals(
        ThreadCommandState.QUEUED, command(fixture.store, chain.turn().threadId(), queued).state());
    assertEquals(4, path(fixture.store, chain.turn().threadId()).entries().size());

    ToolInvocation approved = tool(fixture.store, ready.id());
    fixture.store.transaction(
        tx -> {
          tx.tools().lock(approved.id());
          tx.tools()
              .update(
                  List.of(
                      approved.decideApproval(
                          ToolApprovalDecision.ALLOWED,
                          UUID.randomUUID(),
                          id(2202),
                          null,
                          NOW,
                          NOW)));
          return null;
        });
    transitionTool(fixture.store, ready.id(), tool -> tool.markRunning(NOW));
    transitionTool(
        fixture.store,
        ready.id(),
        tool ->
            tool.succeed(
                new ToolResult("call-1", List.of(new TextResultContent("tool ok")), false, "{}"),
                NOW));
    requestThreadWork(fixture.store, chain.turn().threadId());
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(chain.turn().threadId()));
    assertEquals(
        ThreadCommandState.QUEUED, command(fixture.store, chain.turn().threadId(), queued).state());
    TurnEndPayload closed =
        (TurnEndPayload) path(fixture.store, chain.turn().threadId()).head().payload();
    assertTrue(closed.continueModel());

    fixture.resolver.autoConsistent = true;
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(chain.turn().threadId()));
    TurnStartPayload input =
        (TurnStartPayload) path(fixture.store, chain.turn().threadId()).entries().get(7).payload();
    assertEquals(TurnStartReason.INPUT, input.reason());
    assertEquals(
        ThreadCommandState.APPLIED,
        command(fixture.store, chain.turn().threadId(), queued).state());
  }

  /**
   * Block-native Provider data remains on its owning message content as the tool batch is applied.
   */
  @Test
  void toolSiblingBatchPreservesAssistantBlockProviderData() {
    Fixture fixture = fixture();
    var turn = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    ModelRequestSpec requestSpec = tooledRequest(List.of("bash"));
    ProviderResponse baseResponse = successResponse(List.of("call-1", "call-2"), "bash");
    ProviderBlockData providerData =
        new ProviderBlockData(
            ProviderReplayFormat.ANTHROPIC_MESSAGES,
            new ProviderReplayAffinity(ProviderType.ANTHROPIC, "anthropic", "claude-3-5-sonnet"),
            JsonNodeFactory.instance.objectNode().put("k", "v"));
    ProviderResponse response =
        new ProviderResponse(
            List.of(
                new ProviderTextBlock("response text", providerData),
                new ProviderToolCallBlock(baseResponse.toolCalls().get(0), providerData),
                new ProviderToolCallBlock(baseResponse.toolCalls().get(1), providerData)),
            GenerationStopReason.COMPLETE,
            baseResponse.usage(),
            baseResponse.requestId(),
            baseResponse.serviceTier(),
            List.of(),
            null);
    Long modelId =
        seedModelInvocation(
            fixture.store,
            turn.threadId(),
            turn.turnStartEntryId(),
            turn.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            requestSpec,
            response,
            null);
    Long assistantId =
        fixture.store.transaction(
            tx -> {
              var thread = tx.threads().lock(turn.threadId()).orElseThrow();
              Long id = tx.nextId();
              ModelSelection selection =
                  ModelSelection.model(requestSpec.model().modelRef(), requestSpec.variant().id());
              tx.entries()
                  .insert(
                      new Entry(
                          id,
                          turn.sessionId(),
                          turn.userEntryId(),
                          new BuiltinHistoryPayloadMapper()
                              .assistantPayload(
                                  response, requestSpec.toolBindings(), selection, NOW, null),
                          NOW));
              tx.threads().update(thread.advanceHead(id, NOW));
              return id;
            });
    transitionModel(fixture.store, modelId, model -> model.attachResultEntry(assistantId, NOW));
    seedToolInvocation(
        fixture.store,
        turn.threadId(),
        turn.turnStartEntryId(),
        assistantId,
        0,
        "call-1",
        ToolInvocationStatus.SUCCEEDED);
    seedToolInvocation(
        fixture.store,
        turn.threadId(),
        turn.turnStartEntryId(),
        assistantId,
        1,
        "call-2",
        ToolInvocationStatus.SUCCEEDED);
    requestThreadWork(fixture.store, turn.threadId());

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(turn.threadId()));
    List<Entry> entries = path(fixture.store, turn.threadId()).entries();
    assertEquals(7, entries.size());
    MessagePayload assistantPayload = (MessagePayload) entries.get(3).payload();
    assertEquals(
        providerData,
        ((TextMessageContent) assistantPayload.message().contents().getFirst())
            .providerBlockData());
    assertEquals(
        providerData,
        ((ToolCallMessageContent) assistantPayload.message().contents().get(1))
            .providerBlockData());
    assertEquals(
        AgentMessageRole.TOOL, ((MessagePayload) entries.get(4).payload()).message().role());
    assertEquals(
        AgentMessageRole.TOOL, ((MessagePayload) entries.get(5).payload()).message().role());
    assertInstanceOf(TurnEndPayload.class, entries.get(6).payload());
    assertTrue(toolsByAssistant(fixture.store, assistantId).isEmpty());
    assertNull(
        fixture
            .store
            .transaction(tx -> builtin(fixture.store, tx).findModelInvocation(modelId))
            .orElse(null));
  }

  @Test
  void stableSessionResourceIsMappedWithoutConsumingUpload() {
    Fixture fixture = fixture();
    var chain =
        seedToolChain(
            fixture.store,
            List.of("call-1"),
            ModelInvocationStatus.SUCCEEDED,
            List.of(ToolInvocationStatus.READY));
    UUID fileToken = key(1);
    ResourceRef resource =
        new ResourceRef(
            ResourceRef.sessionResourceUri(fileToken),
            "text/plain",
            "report.txt",
            3L,
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    succeedToolWith(
        fixture.store,
        chain.toolInvocationIds().getFirst(),
        new ToolResult(
            "call-1",
            List.of(new ResourceResultContent(resource, "complete preview")),
            false,
            "{}"));
    requestThreadWork(fixture.store, chain.turn().threadId());

    // batch 只映射已稳定的 Session Resource，不读取 upload/则不执行物化，也不能因此重试或卡死。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(chain.turn().threadId()));

    List<Entry> entries = path(fixture.store, chain.turn().threadId()).entries();
    assertEquals(6, entries.size());
    MessagePayload payload = (MessagePayload) entries.get(4).payload();
    ToolResultMessageContent result =
        (ToolResultMessageContent) payload.message().contents().getFirst();
    ResourceMessageContent mapped =
        assertInstanceOf(ResourceMessageContent.class, result.contents().getFirst());
    assertEquals(fileToken, mapped.fileToken());
    assertEquals("report.txt", mapped.name());
    assertEquals("complete preview", mapped.preview());
    assertInstanceOf(TurnEndPayload.class, entries.get(5).payload());
    assertTrue(toolsByAssistant(fixture.store, chain.assistantEntryId()).isEmpty());
    assertNull(
        fixture
            .store
            .transaction(
                tx -> builtin(fixture.store, tx).findModelInvocation(chain.modelInvocationId()))
            .orElse(null));
    assertNotNull(
        work(fixture.store, new WorkTarget(WorkTargetType.THREAD, chain.turn().threadId())));
  }

  @Test
  void outcomeAppenderRejectsANonterminalInvocationBeforeWritingEntries() {
    Fixture fixture = fixture();
    var chain =
        seedToolChain(
            fixture.store,
            List.of("call-1"),
            ModelInvocationStatus.SUCCEEDED,
            List.of(ToolInvocationStatus.READY));
    ToolInvocation ready = tool(fixture.store, chain.toolInvocationIds().getFirst());
    EntryPath before = path(fixture.store, chain.turn().threadId());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            fixture.store.transaction(
                tx ->
                    ToolOutcomeAppender.append(
                        tx,
                        before.root().sessionId(),
                        chain.assistantEntryId(),
                        ready,
                        ImageInputTier.P1080,
                        NOW)));
    assertEquals(before, path(fixture.store, chain.turn().threadId()));
  }

  /** FAILED/CANCELLED/UNKNOWN sibling outcome payload 精确映射；随后单独 claim 启动 continuation。 */
  @Test
  void toolSiblingBatchMapsFailureCancelledUnknownPayloadsExactly() {
    Fixture fixture = fixture();
    var chain =
        seedToolChain(
            fixture.store,
            List.of("call-1", "call-2", "call-3"),
            ModelInvocationStatus.SUCCEEDED,
            List.of(
                ToolInvocationStatus.FAILED,
                ToolInvocationStatus.CANCELLED,
                ToolInvocationStatus.UNKNOWN));
    requestThreadWork(fixture.store, chain.turn().threadId());
    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));

    var originals = toolsByAssistant(fixture.store, chain.assistantEntryId());

    // claim1：Tool batch 精确映射 FAILED/CANCELLED/UNKNOWN outcome payload 并收尾 TURN_END。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(chain.turn().threadId()));
    List<Entry> batchEntries = path(fixture.store, chain.turn().threadId()).entries();
    assertEquals(8, batchEntries.size());
    String[] expectedText = {"tool failed", "tool cancelled", "tool unknown"};
    ToolResultStatus[] expectedStatus = {
      ToolResultStatus.FAILED, ToolResultStatus.CANCELLED, ToolResultStatus.UNKNOWN
    };
    for (int i = 0; i < 3; i++) {
      MessagePayload toolPayload = (MessagePayload) batchEntries.get(4 + i).payload();
      ToolResultMessageContent result =
          (ToolResultMessageContent) toolPayload.message().contents().get(0);
      assertEquals(expectedText[i], ((TextMessageContent) result.contents().get(0)).text());
      assertTrue(result.error());
      assertTrue(result.detailsJson().contains("\"kind\""));
      ToolResultMetadata metadata = toolPayload.toolResultMetadata();
      assertEquals(expectedStatus[i], metadata.status());
      assertFalse(metadata.synthetic());
      assertNull(metadata.reason());
      assertEquals("call-" + (i + 1), result.toolCallId());
      assertEquals(i, metadata.callIndex());
      assertEquals(chain.assistantEntryId(), metadata.assistantEntryId());
    }

    // 临时行真实物理删除后，Entry 仍能独立核查原冻结 binding。
    for (ToolInvocation original : originals) {
      assertTrue(fixture.store.transaction(tx -> tx.tools().find(original.id())).isEmpty());
    }
    assertTrue(
        fixture
            .store
            .transaction(
                tx -> builtin(fixture.store, tx).findModelInvocation(chain.modelInvocationId()))
            .isEmpty());

    // claim2：下一 claim 才做 continuation。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(chain.turn().threadId()));
    assertEquals(10, path(fixture.store, chain.turn().threadId()).entries().size());
  }

  @Test
  void nonterminalToolSiblingBlocksAndCompletesWorkInOneClaim() {
    Fixture toolFixture = fixture();
    var chain =
        seedToolChain(
            toolFixture.store,
            List.of("call-1", "call-2"),
            ModelInvocationStatus.SUCCEEDED,
            List.of(ToolInvocationStatus.SUCCEEDED, ToolInvocationStatus.READY));
    requestThreadWork(toolFixture.store, chain.turn().threadId());

    // 一个 claim：TOOL_ACTIVE 直接完成 claim（applyToolBatch 未执行），Tool 行与 parent Model 行保持原样。
    assertEquals(ThreadProcessResult.COMPLETED, toolFixture.nextClaim(chain.turn().threadId()));
    List<ToolInvocation> siblings = toolsByAssistant(toolFixture.store, chain.assistantEntryId());
    assertEquals(2, siblings.size());
    assertEquals(ToolInvocationStatus.SUCCEEDED, siblings.get(0).status());
    assertEquals(ToolInvocationStatus.READY, siblings.get(1).status());
    assertNotNull(
        toolFixture
            .store
            .transaction(
                tx -> builtin(toolFixture.store, tx).findModelInvocation(chain.modelInvocationId()))
            .orElse(null));
    assertEquals(4, path(toolFixture.store, chain.turn().threadId()).entries().size());
  }

  @Test
  void toolSiblingCountMismatchIsRejectedAtomically() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    var seeded = seedSucceededToolPhase(fixture.store, baseline, List.of("call-1", "call-2"));
    Long assistantId = seeded.assistantEntryId();
    Long toolId =
        seedToolInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            assistantId,
            0,
            "call-1",
            ToolInvocationStatus.SUCCEEDED);
    requestThreadWork(fixture.store, baseline.threadId());

    // assistant 有 2 个 call 但只有 1 个 sibling：防御性 ISE，不写入任何 TOOL Entry。
    assertThrows(IllegalStateException.class, () -> fixture.nextClaim(baseline.threadId()));
    assertEquals(4, path(fixture.store, baseline.threadId()).entries().size());
    // ISE 回滚后 Tool 行保持原样；ToolInvocation 无 resultEntryId 字段。
    assertEquals(ToolInvocationStatus.SUCCEEDED, tool(fixture.store, toolId).status());
  }

  @Test
  void toolSiblingCountMismatchOnNonterminalSiblingsIsInvariantViolation() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    var seeded = seedSucceededToolPhase(fixture.store, baseline, List.of("call-1", "call-2"));
    Long assistantId = seeded.assistantEntryId();
    Long toolId =
        seedToolInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            assistantId,
            0,
            "call-1",
            ToolInvocationStatus.READY);
    requestThreadWork(fixture.store, baseline.threadId());

    // 2 个 call 但只有 1 个非 terminal sibling：数量一致性校验先于状态分类 -> ISE 回滚，绝非 blocker。
    assertThrows(IllegalStateException.class, () -> fixture.nextClaim(baseline.threadId()));
    assertEquals(4, path(fixture.store, baseline.threadId()).entries().size());
    // ISE 回滚后 Tool 行保持原状；ToolInvocation 无 resultEntryId 字段。
    assertEquals(ToolInvocationStatus.READY, tool(fixture.store, toolId).status());
  }

  @Test
  void assistantWithCallsButEmptySiblingsIsInvariantViolation() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    var seeded = seedSucceededToolPhase(fixture.store, baseline, List.of("call-1", "call-2"));
    Long assistantId = seeded.assistantEntryId();
    // 即使已有 queued USER，空 siblings 仍是不变量违反。
    seedCommandWithIdentity(
        fixture.store,
        baseline.threadId(),
        new UserMessageCommandPayload(userMessage("hi")),
        admittedIdentity(fixture.store, baseline));
    requestThreadWork(fixture.store, baseline.threadId());

    // assistant 有 2 个 call 但没有 sibling：ISE 回滚，resolver 不被调用。
    assertThrows(IllegalStateException.class, () -> fixture.nextClaim(baseline.threadId()));
    assertEquals(4, path(fixture.store, baseline.threadId()).entries().size());
    assertEquals(assistantId, thread(fixture.store, baseline.threadId()).headEntryId());
    assertEquals(0, fixture.resolver.calls);
  }

  @Test
  void nonSucceededModelCannotAttachToAssistantMessage() {
    for (ModelInvocationStatus status :
        List.of(
            ModelInvocationStatus.FAILED,
            ModelInvocationStatus.CANCELLED,
            ModelInvocationStatus.UNKNOWN)) {
      Fixture fixture = fixture();
      var baseline =
          seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
      Long modelId =
          seedModelInvocation(
              fixture.store,
              baseline.threadId(),
              baseline.turnStartEntryId(),
              baseline.userEntryId(),
              status,
              tooledRequest(List.of("bash")),
              null,
              new ModelInvocationError(ProviderErrorKind.TRANSIENT, "boom"));
      Long assistantId = insertAssistantWithCalls(fixture.store, baseline, List.of("call-1"));

      // Store 在 result attach 边界即拒绝非 SUCCEEDED model 指向普通 Assistant MESSAGE。
      assertThrows(
          IllegalArgumentException.class,
          () ->
              transitionModel(fixture.store, modelId, m -> m.attachResultEntry(assistantId, NOW)));
      assertEquals(4, path(fixture.store, baseline.threadId()).entries().size());
      assertEquals(assistantId, thread(fixture.store, baseline.threadId()).headEntryId());
      assertNull(model(fixture.store, modelId).resultEntryId());
      assertEquals(0, fixture.resolver.calls);
    }
  }

  @Test
  void modelResultToolCallsMismatchingAssistantAreRejectedAtAttach() {
    ModelRequestSpec requestSpec = tooledRequest(List.of("bash"));
    ProviderResponse response = successResponse(List.of("call-1", "call-2"), "bash");
    assertAssistantAttachment(requestSpec, response, response, true);
    assertAssistantAttachment(
        requestSpec, response, successResponse(List.of("call-1", "call-X"), "bash"), false);
  }

  private void assertAssistantAttachment(
      ModelRequestSpec requestSpec,
      ProviderResponse response,
      ProviderResponse assistantResponse,
      boolean matches) {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, requestSpec.toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            requestSpec,
            response,
            null);
    var invocation = model(fixture.store, modelId);
    Long assistantId =
        insertAssistantPayload(
            fixture.store,
            baseline,
            new BuiltinHistoryPayloadMapper()
                .assistantPayload(
                    assistantResponse,
                    requestSpec.toolBindings(),
                    invocation.actualSelection(),
                    invocation.requestedAt(),
                    invocation.actualEffort()));
    if (matches) {
      transitionModel(fixture.store, modelId, m -> m.attachResultEntry(assistantId, NOW));
      assertEquals(assistantId, model(fixture.store, modelId).resultEntryId());
      return;
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> transitionModel(fixture.store, modelId, m -> m.attachResultEntry(assistantId, NOW)));
    assertEquals(4, path(fixture.store, baseline.threadId()).entries().size());
    assertEquals(assistantId, thread(fixture.store, baseline.threadId()).headEntryId());
    assertNull(model(fixture.store, modelId).resultEntryId());
    assertTrue(toolsByAssistant(fixture.store, assistantId).isEmpty());
  }

  @Test
  void lostClaimAtToolBatchFenceRollsBackAllMutations() {
    InMemoryBuiltinHarnessStore real = new InMemoryBuiltinHarnessStore();
    Fixture fixture = fixture(claimLosingStore(real, 2));
    var chain =
        seedToolChain(
            real,
            List.of("call-1", "call-2"),
            ModelInvocationStatus.SUCCEEDED,
            List.of(ToolInvocationStatus.SUCCEEDED, ToolInvocationStatus.SUCCEEDED));
    requestThreadWork(real, chain.turn().threadId());
    ClaimedWork claim = claimThreadWork(real, chain.turn().threadId());

    // fence 调用序列：claimOwned（1）-> tool batch final fence（2）丢失 -> 整事务回滚（零 TOOL Entry / 挂载）。
    assertEquals(ThreadProcessResult.LOST_OWNERSHIP, fixture.processor.process(claim));

    assertEquals(4, path(real, chain.turn().threadId()).entries().size());
    // LOST 回滚后 Tool 行保持原状；ToolInvocation 无 resultEntryId 字段。
    assertEquals(
        ToolInvocationStatus.SUCCEEDED, tool(real, chain.toolInvocationIds().get(0)).status());
    assertEquals(
        ToolInvocationStatus.SUCCEEDED, tool(real, chain.toolInvocationIds().get(1)).status());
    assertEquals(chain.assistantEntryId(), thread(real, chain.turn().threadId()).headEntryId());
  }

  private static MutationBatch seedMutationBatch(Fixture fixture, List<String> paths) {
    ToolBinding editBinding = environmentBinding("edit");
    ModelRequestSpec requestSpec = requestWithBindings(List.of(editBinding));
    List<ProviderToolCall> calls =
        IntStream.range(0, paths.size())
            .mapToObj(
                index ->
                    new ProviderToolCall(
                        "call-" + (index + 1), "edit", "{\"path\":\"" + paths.get(index) + "\"}"))
            .toList();
    ProviderResponse response = successResponse(calls);
    var turn = seedOpenInputTurn(fixture.store, requestSpec.toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            turn.threadId(),
            turn.turnStartEntryId(),
            turn.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            requestSpec,
            response,
            null);
    Long assistantEntryId =
        insertAssistantPayload(
            fixture.store,
            turn,
            new BuiltinHistoryPayloadMapper()
                .assistantPayload(
                    response,
                    requestSpec.toolBindings(),
                    ModelSelection.model(
                        requestSpec.model().modelRef(), requestSpec.variant().id()),
                    NOW,
                    null));
    transitionModel(
        fixture.store, modelId, model -> model.attachResultEntry(assistantEntryId, NOW));
    List<Long> invocationIds =
        IntStream.range(0, calls.size())
            .mapToObj(
                index -> {
                  ProviderToolCall call = calls.get(index);
                  return seedReadyToolInvocation(
                      fixture.store,
                      turn.threadId(),
                      turn.turnStartEntryId(),
                      assistantEntryId,
                      index,
                      new ToolCall(call.id(), call.name(), call.argumentsJson()),
                      editBinding);
                })
            .toList();
    return new MutationBatch(turn.threadId(), assistantEntryId, invocationIds);
  }

  private enum MutationOutcome {
    SUCCESS,
    FAILURE,
    REJECTION,
    CANCELLATION
  }

  private record MutationBatch(Long threadId, Long assistantEntryId, List<Long> invocationIds) {}
}
