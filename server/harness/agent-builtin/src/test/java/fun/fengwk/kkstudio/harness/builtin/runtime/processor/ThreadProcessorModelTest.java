package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.Fixture;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.NOW;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.claimLosingStore;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.claimThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.hostBindingWithSchema;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.insertAssistantWithCalls;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.model;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.path;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.plainRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.requestThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.requestWithBindings;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedCommand;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedModelInvocation;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedOpenInputTurn;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.successResponse;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.thread;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.tooledRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.toolsByAssistant;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.work;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.IntegerSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayAffinity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ThreadProcessor terminal Model apply：每个 claim 恰执行一个动作的成功 / 错误 / blocker / 非 applicable head /
 * fence 回滚。
 */
class ThreadProcessorModelTest extends ThreadProcessorTestBase {

  @Test
  void modelSuccessWithoutToolsAppliesAssistantAndClosesTurnInOneClaim() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            plainRequest(),
            successResponse(List.of(), "bash"),
            null);
    requestThreadWork(fixture.store, baseline.threadId());
    long versionBeforeApply = thread(fixture.store, baseline.threadId()).version();

    // terminal no-tool：一个 claim 只 apply/close（COMPLETE 无 calls 关闭 turn），无 queued input 不请求 THREAD。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(5, path.entries().size());
    Entry assistant = path.entries().get(3);
    MessagePayload assistantPayload = (MessagePayload) assistant.payload();
    assertEquals(AgentMessageRole.ASSISTANT, assistantPayload.message().role());
    assertEquals(1, assistantPayload.message().contents().size());
    assertEquals(
        "response text",
        ((TextMessageContent) assistantPayload.message().contents().get(0)).text());
    assertNotNull(assistantPayload.assistantMetadata());
    // COMPLETE 无 calls 关闭 turn：Model 行被物理删除，Assistant Entry 仍存在于 path。
    assertNull(
        fixture
            .store
            .transaction(tx -> builtin(fixture.store, tx).findModelInvocation(modelId))
            .orElse(null));
    TurnEndPayload end = (TurnEndPayload) path.entries().get(4).payload();
    assertEquals(baseline.turnStartEntryId(), end.turnStartEntryId());
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertFalse(end.continueModel());
    assertEquals(
        path.entries().get(4).id(), thread(fixture.store, baseline.threadId()).headEntryId());
    assertEquals(versionBeforeApply + 1, thread(fixture.store, baseline.threadId()).version());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
  }

  /** Terminal model materialization keeps each Provider field on its owning assistant block. */
  @Test
  void modelSuccessPersistsProviderDataOnAssistantThinkingBlock() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    ProviderBlockData providerData =
        new ProviderBlockData(
            ProviderReplayFormat.GEMINI_CONTENT,
            new ProviderReplayAffinity(ProviderType.GOOGLE, "google", "gemini-3.8-flash"),
            "gemini-function-call-signature",
            null,
            null,
            JsonNodeFactory.instance.objectNode());
    ProviderResponse base = successResponse(List.of(), "bash");
    ProviderResponse response =
        new ProviderResponse(
            List.of(
                new ProviderThinkingBlock("thought", providerData),
                new ProviderTextBlock("response text")),
            base.stopReason(),
            base.usage(),
            base.requestId(),
            base.serviceTier(),
            base.toolCallDiagnostics(),
            null);
    seedModelInvocation(
        fixture.store,
        baseline.threadId(),
        baseline.turnStartEntryId(),
        baseline.userEntryId(),
        ModelInvocationStatus.SUCCEEDED,
        plainRequest(),
        response,
        null);
    requestThreadWork(fixture.store, baseline.threadId());

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    MessagePayload assistant =
        (MessagePayload) path(fixture.store, baseline.threadId()).entries().get(3).payload();
    ThinkingMessageContent thought =
        (ThinkingMessageContent) assistant.message().contents().getFirst();
    assertEquals("gemini-function-call-signature", thought.providerBlockData().signature());
  }

  /** no-tool terminal 关闭 turn 但已有 queued USER：applyModel 同事务先请求 THREAD 再 complete（wake 可被消费）。 */
  @Test
  void noToolTerminalWithQueuedMessageKeepsThreadWorkForDeferredInput() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    seedModelInvocation(
        fixture.store,
        baseline.threadId(),
        baseline.turnStartEntryId(),
        baseline.userEntryId(),
        ModelInvocationStatus.SUCCEEDED,
        plainRequest(),
        successResponse(List.of(), "bash"),
        null);
    seedCommand(
        fixture.store,
        baseline.threadId(),
        new UserMessageCommandPayload(userMessage("follow-up")));
    fixture.resolver.autoConsistent = true;

    // claim1：closed apply（COMPLETE 无 calls）按 queued 快照先 request THREAD 再 complete。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    // close 后无 continuation 义务，但 queued USER 使 THREAD Work 保留（lease 已清，wakeVersion 抬升）。
    Work threadWork =
        work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId()));
    assertNotNull(threadWork);
    assertNull(threadWork.leaseToken());
    assertEquals(2L, threadWork.wakeVersion());

    // claim2：保留的 wake 可被消费（非丢失）-> queued USER 启动 INPUT turn，命令被 consume。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(8, path.entries().size());
    TurnStartPayload start = (TurnStartPayload) path.entries().get(6).payload();
    assertEquals(TurnStartReason.INPUT, start.reason());
    MessagePayload user = (MessagePayload) path.entries().get(7).payload();
    assertEquals(AgentMessageRole.USER, user.message().role());
    assertEquals("follow-up", ((TextMessageContent) user.message().contents().get(0)).text());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
  }

  @Test
  void modelSuccessWithToolCallsMaterializesAllToolInvocationsAndRequestsToolWorkInOneClaim() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            tooledRequest(List.of("bash")),
            successResponse(List.of("call-1", "call-2"), "bash"),
            null);
    requestThreadWork(fixture.store, baseline.threadId());
    long versionBeforeApply = thread(fixture.store, baseline.threadId()).version();

    // 一个 claim：active Tool phase 只 materialize 并请求 TOOL Work，完成 claim；THREAD Work 不保留。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(4, path.entries().size());
    Entry assistant = path.entries().get(3);
    MessagePayload assistantPayload = (MessagePayload) assistant.payload();
    List<ToolCallMessageContent> calls = new ArrayList<>();
    for (var content : assistantPayload.message().contents()) {
      if (content instanceof ToolCallMessageContent call) {
        calls.add(call);
      }
    }
    assertEquals(2, calls.size());
    assertEquals("call-1", calls.get(0).toolCallId());
    assertEquals("call-2", calls.get(1).toolCallId());
    assertEquals(assistant.id(), model(fixture.store, modelId).resultEntryId());
    List<ToolInvocation> tools = toolsByAssistant(fixture.store, assistant.id());
    assertEquals(2, tools.size());
    for (int callIndex = 0; callIndex < 2; callIndex++) {
      ToolInvocation tool = tools.get(callIndex);
      assertEquals(callIndex, tool.callIndex());
      assertEquals(ToolInvocationStatus.READY, tool.status());
      assertEquals(0, tool.attempt());
      assertNull(tool.approval());
      assertEquals(baseline.threadId(), tool.threadId());
      assertEquals(baseline.turnStartEntryId(), tool.turnStartEntryId());
      assertEquals("bash", tool.binding().descriptor().name());
      assertEquals(calls.get(callIndex).toolCallId(), tool.call().id());
      assertEquals("{}", tool.call().argumentsJson());
      assertNotNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, tool.id())));
    }
    assertEquals(assistant.id(), thread(fixture.store, baseline.threadId()).headEntryId());
    assertEquals(versionBeforeApply + 1, thread(fixture.store, baseline.threadId()).version());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
  }

  /**
   * Provider 原始 function_call 必须在 Model、assistant history 与 durable ToolInvocation
   * 三处精确一致；执行边界再生成归一化 副本，避免 strict schema 为原可选字段填入 null 后阻断执行。
   */
  @Test
  void modelSuccessPreservesRawCallAndDefersNormalizationToExecutionBoundary() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    InputSchema schema =
        new InputSchema(
            "arguments",
            Map.of("path", new StringSchema(null), "offset", new IntegerSchema(null)),
            Set.of(),
            false);
    ToolBinding binding = hostBindingWithSchema("read", schema);
    String rawArguments = "{\"path\":null,\"offset\":\"10\"}";
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            requestWithBindings(List.of(binding)),
            successResponse(List.of(new ProviderToolCall("call-1", "read", rawArguments))),
            null);
    requestThreadWork(fixture.store, baseline.threadId());

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    Entry assistant = path(fixture.store, baseline.threadId()).head();
    ToolCallMessageContent historyCall =
        (ToolCallMessageContent)
            ((MessagePayload) assistant.payload())
                .message().contents().stream()
                    .filter(ToolCallMessageContent.class::isInstance)
                    .findFirst()
                    .orElseThrow();
    assertEquals(rawArguments, historyCall.argumentsJson());
    assertEquals(
        rawArguments,
        model(fixture.store, modelId).result().toolCalls().getFirst().argumentsJson());

    ToolInvocation invocation = toolsByAssistant(fixture.store, assistant.id()).getFirst();
    assertEquals(ToolInvocationStatus.READY, invocation.status());
    assertEquals(rawArguments, invocation.call().argumentsJson());
    assertEquals(
        "{\"offset\":10}",
        new ToolInvocationRequest(invocation.call(), invocation.binding()).call().argumentsJson());
    assertNotNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, invocation.id())));
  }

  @Test
  void modelTerminalErrorsMapToAssistantErrorAndFailedTurnEnd() {
    List<ModelInvocationStatus> statuses =
        List.of(
            ModelInvocationStatus.FAILED,
            ModelInvocationStatus.CANCELLED,
            ModelInvocationStatus.UNKNOWN);
    for (ModelInvocationStatus status : statuses) {
      Fixture fixture = fixture();
      var baseline =
          seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
      ModelInvocationError error =
          status == ModelInvocationStatus.CANCELLED
              ? new ModelInvocationError(ProviderErrorKind.CANCELLED, "cancelled")
              : new ModelInvocationError(ProviderErrorKind.TRANSIENT, "model boom");
      Long modelId =
          seedModelInvocation(
              fixture.store,
              baseline.threadId(),
              baseline.turnStartEntryId(),
              baseline.userEntryId(),
              status,
              plainRequest(),
              null,
              error);
      requestThreadWork(fixture.store, baseline.threadId());

      // 一个 claim：terminal failure / cancel / unknown 关闭 turn（无 queued input 不请求 THREAD）。
      assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

      EntryPath path = path(fixture.store, baseline.threadId());
      assertEquals(5, path.entries().size());
      Entry errorEntry = path.entries().get(3);
      AssistantErrorPayload errorPayload = (AssistantErrorPayload) errorEntry.payload();
      assertEquals(error.kind().name(), errorPayload.error().code());
      assertEquals(error.message(), errorPayload.error().message());
      // terminal failure / cancel / unknown 关闭 turn：Model 行被物理删除，error Entry 仍存在。
      assertNull(
          fixture
              .store
              .transaction(tx -> builtin(fixture.store, tx).findModelInvocation(modelId))
              .orElse(null));
      TurnEndPayload end = (TurnEndPayload) path.entries().get(4).payload();
      assertEquals(TurnEndOutcome.FAILED, end.outcome());
      assertFalse(end.continueModel());
      assertEquals(TurnEndReason.TURN_FAILED, end.reason());
      assertEquals(
          path.entries().get(4).id(), thread(fixture.store, baseline.threadId()).headEntryId());
    }
  }

  /** 大体积上游错误正文（HTTP 404 HTML）导致的 terminal FAILED 必须在单个 claim 内完整结算，而不是抛异常挂起。 */
  @Test
  void modelTerminalErrorWithLargeUpstreamHttpBodySettlesWithoutHanging() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    String body =
        "\n<!DOCTYPE html>\n<html>\n<body>\n  "
            + "not found ".repeat(600)
            + "错误\n</body>\n</html>\n  ";
    String message = "HTTP 404\n" + body;
    ModelInvocationError error =
        new ModelInvocationError(ProviderErrorKind.INVALID_REQUEST, message);
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.FAILED,
            plainRequest(),
            null,
            error);
    requestThreadWork(fixture.store, baseline.threadId());

    // 一个 claim 内完整结算，而不是再次抛出并让 THREAD Work 反复被 claim。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(5, path.entries().size());
    AssistantErrorPayload errorPayload = (AssistantErrorPayload) path.entries().get(3).payload();
    assertEquals("INVALID_REQUEST", errorPayload.error().code());
    assertEquals(message, errorPayload.error().message());
    TurnEndPayload end = (TurnEndPayload) path.entries().get(4).payload();
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertEquals(TurnEndReason.TURN_FAILED, end.reason());
    assertNull(
        fixture
            .store
            .transaction(tx -> builtin(fixture.store, tx).findModelInvocation(modelId))
            .orElse(null));
    // THREAD Work 完成且无残留 wake：失败 turn 收敛为单条 ASSISTANT_ERROR + TURN_END，不产生重复条目。
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
    assertEquals(5, path(fixture.store, baseline.threadId()).entries().size());

    // 正常新输入可继续：失败 turn 已关闭，后续 USER 命令在一个新 claim 中启动下一个 INPUT turn。
    fixture.resolver.autoConsistent = true;
    seedCommand(
        fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("continue")));
    requestThreadWork(fixture.store, baseline.threadId());
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath after = path(fixture.store, baseline.threadId());
    TurnStartPayload nextStart = (TurnStartPayload) after.entries().get(6).payload();
    assertEquals(TurnStartReason.INPUT, nextStart.reason());
    MessagePayload nextUser = (MessagePayload) after.entries().get(7).payload();
    assertEquals(AgentMessageRole.USER, nextUser.message().role());
  }

  @Test
  void modelTerminalWithBasisOffCurrentBranchIsNotApplied() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            plainRequest(),
            successResponse(List.of(), "bash"),
            null);
    // head relocation 回 TURN_START：open turn 仍在但 head != requestHead（USER），model 不 applicable。
    inTx(
        fixture,
        tx -> {
          var current = tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.threads().update(current.advanceHead(baseline.turnStartEntryId(), NOW));
          return null;
        });
    requestThreadWork(fixture.store, baseline.threadId());

    // 一个 claim：idle quiesce（不 apply 非 applicable model、不启动 turn）。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    assertEquals(2, path(fixture.store, baseline.threadId()).entries().size());
    assertNull(model(fixture.store, modelId).resultEntryId());
    assertEquals(0, fixture.resolver.calls);
  }

  @Test
  void descendantHeadStaleTerminalModelIsNotAppliedAndNormalizes() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            plainRequest(),
            successResponse(List.of(), "bash"),
            null);
    // head relocation 到 requestHead 的 descendant（独立 ASSISTANT Entry）：model 仍 terminal 未挂结果但不
    // applicable。
    insertAssistantWithCalls(fixture.store, baseline, List.of());
    seedCommand(
        fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("hi")));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));

    // 一个 claim：stale model 不 apply；queued USER 触发历史 open Turn 的 INPUT normalization。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    assertNull(model(fixture.store, modelId).resultEntryId());
    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(8, path.entries().size());
    TurnEndPayload end = (TurnEndPayload) path.entries().get(4).payload();
    assertEquals(TurnEndOutcome.CANCELLED, end.outcome());
    assertEquals(TurnEndReason.HISTORY_CUT, end.reason());
    TurnStartPayload newTurn = (TurnStartPayload) path.entries().get(6).payload();
    assertEquals(TurnStartReason.INPUT, newTurn.reason());
    assertEquals(1, fixture.resolver.calls);
  }

  @Test
  void nonterminalModelBlocksAndCompletesWorkInOneClaim() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.READY,
            plainRequest(),
            null,
            null);
    requestThreadWork(fixture.store, baseline.threadId());

    // 一个 claim：model 仍活跃则直接完成 claim（不启动 turn、不循环）。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    assertEquals(3, path(fixture.store, baseline.threadId()).entries().size());
    assertNull(model(fixture.store, modelId).resultEntryId());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
    assertEquals(0, fixture.resolver.calls);
  }

  /**
   * COMPLETE + unknown tool：immediate FAILED(UNKNOWN_TOOL) 槽位（binding null），无 TOOL Work，自唤醒 THREAD
   * 反馈模型。分三个 claim：Model apply -> Tool batch -> continuation。
   */
  @Test
  void unknownToolCallMaterializesImmediateFailedInvocationAndFeedsBackToModel() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            tooledRequest(List.of("bash")),
            successResponse(List.of("call-1"), "unknown-tool"),
            null);
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));

    // claim1：Model apply 物化 immediate FAILED(UNKNOWN_TOOL) 槽位，仅请求 THREAD、完成 claim（不写 TURN_END）。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath afterModel = path(fixture.store, baseline.threadId());
    assertEquals(4, afterModel.entries().size());
    Entry assistant = afterModel.entries().get(3);
    assertEquals(assistant.id(), model(fixture.store, modelId).resultEntryId());
    List<ToolInvocation> slots = toolsByAssistant(fixture.store, assistant.id());
    assertEquals(1, slots.size());
    assertEquals(ToolInvocationStatus.FAILED, slots.get(0).status());
    assertEquals("UNKNOWN_TOOL", slots.get(0).error().kind());
    assertNull(slots.get(0).binding());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, slots.get(0).id())));
    // 全部 immediate terminal：applyModel 已自唤醒 THREAD，行保留。
    assertNotNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));

    // claim2：Tool batch 一次 append outcomes + continueModel TURN_END，删除 children+parent，请求 THREAD 后
    // complete。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath afterBatch = path(fixture.store, baseline.threadId());
    assertEquals(6, afterBatch.entries().size());
    // 反馈错误：TOOL entry（renderer fallback "tool"）+ TURN_END(COMPLETED, continueModel=true)。
    MessagePayload toolResult = (MessagePayload) afterBatch.entries().get(4).payload();
    assertEquals(AgentMessageRole.TOOL, toolResult.message().role());
    assertEquals(
        "tool", ((ToolResultMessageContent) toolResult.message().contents().get(0)).rendererKey());
    TurnEndPayload end = (TurnEndPayload) afterBatch.entries().get(5).payload();
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertTrue(end.continueModel());
    assertNull(
        fixture
            .store
            .transaction(tx -> builtin(fixture.store, tx).findModelInvocation(modelId))
            .orElse(null));
    assertTrue(toolsByAssistant(fixture.store, assistant.id()).isEmpty());
    assertNotNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));

    // claim3：下一 claim 才创建 continuation Model 并请求 MODEL Work（consumed 本 claim，THREAD 行被清除）。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(8, path.entries().size());
    TurnStartPayload continuation = (TurnStartPayload) path.entries().get(7).payload();
    assertEquals(TurnStartReason.CONTINUATION, continuation.reason());
    ModelInvocation continuationModel =
        inTx(
                fixture,
                tx ->
                    builtin(fixture.store, tx)
                        .findModelInvocationByTurn(baseline.threadId(), path.entries().get(7).id()))
            .orElseThrow();
    assertNotNull(
        work(fixture.store, new WorkTarget(BuiltinWorkType.MODEL, continuationModel.id())));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
    assertEquals(1, fixture.resolver.calls);
  }

  /** COMPLETE + schema-invalid call：immediate FAILED(INVALID_TOOL_ARGUMENTS)，binding 保留，反馈模型。 */
  @Test
  void schemaInvalidToolCallMaterializesImmediateFailedInvocationAndFeedsBackToModel() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    seedModelInvocation(
        fixture.store,
        baseline.threadId(),
        baseline.turnStartEntryId(),
        baseline.userEntryId(),
        ModelInvocationStatus.SUCCEEDED,
        tooledRequest(List.of("bash")),
        successResponse(List.of(new ProviderToolCall("call-1", "bash", "{\"unexpected\":1}"))),
        null);
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));

    // claim1：Model apply（schema-invalid immediate FAILED 槽位）-> 请求 THREAD。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    assertEquals(4, path(fixture.store, baseline.threadId()).entries().size());
    // claim2：Tool batch 反馈 INVALID_TOOL_ARGUMENTS -> TURN_END(COMPLETED, continueModel=true) -> 请求
    // THREAD。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath afterBatch = path(fixture.store, baseline.threadId());
    assertEquals(6, afterBatch.entries().size());
    assertTrue(toolsByAssistant(fixture.store, afterBatch.entries().get(3).id()).isEmpty());
    TurnEndPayload end = (TurnEndPayload) afterBatch.entries().get(5).payload();
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertTrue(end.continueModel());
    // claim3：continuation。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    assertEquals(8, path(fixture.store, baseline.threadId()).entries().size());
    assertEquals(1, fixture.resolver.calls);
  }

  /** COMPLETE + mixed batch：每 call 一个槽位，只为 READY 请求 TOOL Work，FAILED 槽位等待 batch 应用。 */
  @Test
  void mixedToolCallBatchRequestsToolWorkOnlyForReadySlots() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    seedModelInvocation(
        fixture.store,
        baseline.threadId(),
        baseline.turnStartEntryId(),
        baseline.userEntryId(),
        ModelInvocationStatus.SUCCEEDED,
        tooledRequest(List.of("bash")),
        successResponse(
            List.of(
                new ProviderToolCall("call-1", "bash", "{}"),
                new ProviderToolCall("call-2", "undeclared", "{}"),
                new ProviderToolCall("call-3", "bash", "{\"unexpected\":1}"))),
        null);
    requestThreadWork(fixture.store, baseline.threadId());

    // READY 槽位使 batch 非全部 terminal：一个 claim 只 materialize + 请求 TOOL Work，不写 TURN_END、不自唤醒 THREAD。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    Long assistantId = thread(fixture.store, baseline.threadId()).headEntryId();
    List<ToolInvocation> tools = toolsByAssistant(fixture.store, assistantId);
    assertEquals(3, tools.size());
    assertEquals(ToolInvocationStatus.READY, tools.get(0).status());
    assertEquals(ToolInvocationStatus.FAILED, tools.get(1).status());
    assertEquals("UNKNOWN_TOOL", tools.get(1).error().kind());
    assertNull(tools.get(1).binding());
    assertEquals(ToolInvocationStatus.FAILED, tools.get(2).status());
    assertEquals("INVALID_TOOL_ARGUMENTS", tools.get(2).error().kind());
    assertNotNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, tools.get(0).id())));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, tools.get(1).id())));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, tools.get(2).id())));
    assertEquals(4, path(fixture.store, baseline.threadId()).entries().size());
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
  }

  /** LENGTH 无 calls：failed turn，stable reason OUTPUT_TRUNCATED，零 ToolInvocation。 */
  @Test
  void lengthWithoutCallsClosesFailedTurnWithOutputTruncated() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            tooledRequest(List.of("bash")),
            successResponse("partial text", List.of(), GenerationStopReason.LENGTH),
            null);
    requestThreadWork(fixture.store, baseline.threadId());

    // 一个 claim：LENGTH 无 calls 关闭 turn（无 queued input 不请求 THREAD）。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(5, path.entries().size());
    MessagePayload assistant = (MessagePayload) path.entries().get(3).payload();
    assertEquals(
        "partial text", ((TextMessageContent) assistant.message().contents().get(0)).text());
    TurnEndPayload end = (TurnEndPayload) path.entries().get(4).payload();
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertEquals(TurnEndReason.OUTPUT_TRUNCATED, end.reason());
    assertFalse(end.continueModel());
    assertEquals(0, toolsByAssistant(fixture.store, path.entries().get(3).id()).size());
    // LENGTH 无 calls 关闭 turn：Model 行被物理删除。
    assertNull(
        fixture
            .store
            .transaction(tx -> builtin(fixture.store, tx).findModelInvocation(modelId))
            .orElse(null));
  }

  /** FILTERED：failed turn，stable reason CONTENT_FILTERED，零 ToolInvocation。 */
  @Test
  void filteredResponseClosesFailedTurnWithContentFiltered() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            tooledRequest(List.of("bash")),
            successResponse("", List.of(), GenerationStopReason.FILTERED),
            null);
    requestThreadWork(fixture.store, baseline.threadId());

    // 一个 claim：FILTERED 关闭 turn。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(5, path.entries().size());
    TurnEndPayload end = (TurnEndPayload) path.entries().get(4).payload();
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertEquals(TurnEndReason.CONTENT_FILTERED, end.reason());
    assertFalse(end.continueModel());
    assertEquals(0, toolsByAssistant(fixture.store, path.entries().get(3).id()).size());
    // FILTERED 关闭 turn：Model 行被物理删除。
    assertNull(
        fixture
            .store
            .transaction(tx -> builtin(fixture.store, tx).findModelInvocation(modelId))
            .orElse(null));
  }

  /**
   * CONTINUE：provider 协议要求立即续写。apply 在同一 claim 关闭 COMPLETED(continueModel=true) 并请求 THREAD，下一 claim
   * 由既有 durable continuation 启动 TURN_START(CONTINUATION) + MODEL Work。
   */
  @Test
  void continuationResponseClosesCompletedTurnAndStartsNextModelOnFollowingClaim() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    Long modelId =
        seedModelInvocation(
            fixture.store,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            tooledRequest(List.of("bash")),
            successResponse("paused text", List.of(), GenerationStopReason.CONTINUE),
            null);
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));

    // claim1：CONTINUE 关闭 COMPLETED(continueModel=true)，无 queued input 也机械请求 THREAD。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(5, path.entries().size());
    MessagePayload assistant = (MessagePayload) path.entries().get(3).payload();
    assertEquals(
        "paused text", ((TextMessageContent) assistant.message().contents().get(0)).text());
    assertEquals(GenerationStopReason.CONTINUE, assistant.assistantMetadata().stopReason());
    assertEquals(0, toolsByAssistant(fixture.store, path.entries().get(3).id()).size());
    TurnEndPayload end = (TurnEndPayload) path.entries().get(4).payload();
    assertEquals(baseline.turnStartEntryId(), end.turnStartEntryId());
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertTrue(end.continueModel());
    assertNull(end.reason());
    // 关闭 turn：Model 行被物理删除，续写义务只由 durable continueModel=true TURN_END 表达。
    assertNull(
        fixture
            .store
            .transaction(tx -> builtin(fixture.store, tx).findModelInvocation(modelId))
            .orElse(null));
    Work threadWork =
        work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId()));
    assertNotNull(threadWork);
    assertNull(threadWork.leaseToken());

    // claim2：保留的 wake 偿还 continueModel obligation，启动 continuation 并只请求 MODEL Work。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath continued = path(fixture.store, baseline.threadId());
    assertEquals(7, continued.entries().size());
    assertEquals(
        TurnStartReason.CONTINUATION,
        ((TurnStartPayload) continued.entries().get(6).payload()).reason());
    ModelInvocation continuationModel =
        inTx(
                fixture,
                tx ->
                    builtin(fixture.store, tx)
                        .findModelInvocationByTurn(
                            baseline.threadId(), continued.entries().get(6).id()))
            .orElseThrow();
    assertNotNull(
        work(fixture.store, new WorkTarget(BuiltinWorkType.MODEL, continuationModel.id())));
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
    assertEquals(1, fixture.resolver.calls);
  }

  /** LENGTH 有 calls：每个 observed call 一个 immediate FAILED(MODEL_OUTPUT_TRUNCATED)，执行零个并反馈模型。 */
  @Test
  void lengthWithCallsMaterializesTruncatedFailuresAndFeedsBackToModel() {
    Fixture fixture = fixture();
    var baseline = seedOpenInputTurn(fixture.store, tooledRequest(List.of("bash")).toolBindings());
    seedModelInvocation(
        fixture.store,
        baseline.threadId(),
        baseline.turnStartEntryId(),
        baseline.userEntryId(),
        ModelInvocationStatus.SUCCEEDED,
        tooledRequest(List.of("bash")),
        successResponse(
            "partial",
            List.of(
                new ProviderToolCall("call-1", "bash", "{}"),
                new ProviderToolCall("call-2", "bash", "{}")),
            GenerationStopReason.LENGTH),
        null);
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.results.add(new TurnResolver.Resolved(plainRequest()));

    // claim1：Model apply materialize 两个 immediate FAILED(MODEL_OUTPUT_TRUNCATED) 槽位 -> 请求 THREAD。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath afterModel = path(fixture.store, baseline.threadId());
    assertEquals(4, afterModel.entries().size());
    var slots = toolsByAssistant(fixture.store, afterModel.head().id());
    assertEquals(2, slots.size());
    for (var slot : slots) {
      assertEquals(ToolInvocationStatus.FAILED, slot.status());
      assertEquals(0, slot.attempt());
      assertEquals("MODEL_OUTPUT_TRUNCATED", slot.error().kind());
      assertNull(work(fixture.store, new WorkTarget(WorkTargetType.TOOL, slot.id())));
    }
    // claim2：Tool batch 反馈两个 LENGTH 错误 -> TURN_END(COMPLETED, continueModel=true)。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath afterBatch = path(fixture.store, baseline.threadId());
    assertEquals(7, afterBatch.entries().size());
    assertEquals(
        AgentMessageRole.TOOL,
        ((MessagePayload) afterBatch.entries().get(4).payload()).message().role());
    assertEquals(
        AgentMessageRole.TOOL,
        ((MessagePayload) afterBatch.entries().get(5).payload()).message().role());
    TurnEndPayload end = (TurnEndPayload) afterBatch.entries().get(6).payload();
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertTrue(end.continueModel());
    // 全部 immediate FAILED 槽位所在的 batch 已应用并物理删除 rows。
    assertTrue(toolsByAssistant(fixture.store, afterBatch.entries().get(3).id()).isEmpty());
    // claim3：下一 claim 才 start continuation。
    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));
    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(9, path.entries().size());
    assertEquals(
        TurnStartReason.CONTINUATION,
        ((TurnStartPayload) path.entries().get(8).payload()).reason());
    assertEquals(1, fixture.resolver.calls);
  }

  @Test
  void lostClaimAtModelApplyFenceRollsBackAllMutations() {
    InMemoryBuiltinHarnessStore real = new InMemoryBuiltinHarnessStore();
    Fixture fixture = fixture(claimLosingStore(real, 2));
    var baseline = seedOpenInputTurn(real, tooledRequest(List.of("bash")).toolBindings());
    Long modelId =
        seedModelInvocation(
            real,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.userEntryId(),
            ModelInvocationStatus.SUCCEEDED,
            plainRequest(),
            successResponse(List.of(), "bash"),
            null);
    requestThreadWork(real, baseline.threadId());
    long versionBeforeApply = thread(real, baseline.threadId()).version();
    ClaimedWork claim = claimThreadWork(real, baseline.threadId());

    // fence 调用序列：process 前置 claimOwned（1）-> applyModel final fence（2）丢失 -> 整事务回滚（零 mutation）。
    assertEquals(ThreadProcessResult.LOST_OWNERSHIP, fixture.processor.process(claim));

    assertEquals(3, path(real, baseline.threadId()).entries().size());
    assertNull(model(real, modelId).resultEntryId());
    assertEquals(baseline.userEntryId(), thread(real, baseline.threadId()).headEntryId());
    assertEquals(versionBeforeApply, thread(real, baseline.threadId()).version());
  }
}
