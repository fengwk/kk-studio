package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.builtin.ModelRequestSpecTestSupport.spec;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.Fixture;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.builtinExecution;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.claimThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.command;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.path;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.requestFor;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.requestThreadWork;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.seedCommand;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.work;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Resolved 请求与 candidate branch 事实的机械一致性校验：任何不一致都是 Resolver 契约 / 编程错误，此刻零 durable mutation，随后按确定性
 * 失败落 durable AssistantError + FAILED TURN_END 并结算 Join——绝不创建 ModelInvocation，也绝不无限 reschedule。
 */
class ThreadProcessorResolvedValidationTest extends ThreadProcessorTestBase {

  @Test
  void environmentBoundToolBindsDirectEnvironmentIdOnBranchWithoutDirectory() {
    // environment-required tool 的 environmentId 与 branch 事实不构成冲突，正常落库。
    Fixture fixture = fixture();
    var baseline = seedBaseline(fixture.store);
    seedCommand(
        fixture.store, baseline.threadId(), new UserMessageCommandPayload(userMessage("hi")));
    requestThreadWork(fixture.store, baseline.threadId());
    ModelRequestSpec resolved = requestWithEnvironmentTool(branchSettings());
    fixture.resolver.results.add(new TurnResolver.Resolved(resolved));
    ClaimedWork claim = claimThreadWork(fixture.store, baseline.threadId());

    assertEquals(ThreadProcessResult.COMPLETED, fixture.processor.process(claim));
    // SYSTEM baseline 与本轮 TURN_START / USER 同事务落库；environment-required tool 不引入额外目录事实。
    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(4, path.entries().size());
    var invocation =
        inTx(
                fixture,
                tx ->
                    builtin(fixture.store, tx)
                        .findModelInvocationByTurn(baseline.threadId(), path.entries().get(2).id()))
            .orElseThrow();
    assertEquals(ModelInvocationStatus.READY, invocation.status());
    assertEquals(
        resolved.toolBindings().getFirst().environmentId(),
        invocation.requestSpec().toolBindings().getFirst().environmentId());
    assertNotNull(work(fixture.store, new WorkTarget(BuiltinWorkType.MODEL, invocation.id())));
  }

  @Test
  void modelMismatchBecomesDurableFailure() {
    assertMismatchBecomesDurableFailure(
        requestFor(
            new BranchSettings(branchSettings().agentId(), BuiltinExecution.of(id(103), "v1"))));
  }

  @Test
  void variantMismatchBecomesDurableFailure() {
    assertMismatchBecomesDurableFailure(
        requestFor(
            new BranchSettings(branchSettings().agentId(), BuiltinExecution.of(id(102), "v9"))));
  }

  private void assertMismatchBecomesDurableFailure(ModelRequestSpec mismatchedSpec) {
    Fixture fixture = fixture();
    var baseline = seedBaseline(fixture.store);
    UUID userCommand =
        seedCommand(
            fixture.store,
            baseline.threadId(),
            new UserMessageCommandPayload(userMessage("hi")),
            BuiltinExecution.of(id(102), "v1"));
    requestThreadWork(fixture.store, baseline.threadId());
    fixture.resolver.results.add(new TurnResolver.Resolved(mismatchedSpec));

    assertEquals(ThreadProcessResult.COMPLETED, fixture.nextClaim(baseline.threadId()));

    // 契约失败没有产生 resolved request：durable 只落 AssistantError + FAILED TURN_END。
    EntryPath path = path(fixture.store, baseline.threadId());
    assertEquals(5, path.entries().size());
    TurnStartPayload turnStart = (TurnStartPayload) path.entries().get(1).payload();
    assertEquals(TurnStartReason.INPUT, turnStart.reason());
    AssistantErrorPayload error = (AssistantErrorPayload) path.entries().get(3).payload();
    assertEquals("TURN_RESOLVE_FAILED", error.error().code());
    TurnEndPayload end = (TurnEndPayload) path.entries().get(4).payload();
    assertEquals(path.entries().get(1).id(), end.turnStartEntryId());
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    assertEquals(
        ThreadCommandState.APPLIED,
        command(fixture.store, baseline.threadId(), userCommand).state());
    // 零 Invocation mutation：候选 TURN_START 下不存在任何 ModelInvocation。
    assertTrue(
        inTx(
                fixture,
                tx ->
                    builtin(fixture.store, tx)
                        .findModelInvocationByTurn(baseline.threadId(), path.entries().get(1).id()))
            .isEmpty());
    // 无 deferred demand：不保留 THREAD Work（确定性失败不自我重排）。
    assertNull(work(fixture.store, new WorkTarget(WorkTargetType.THREAD, baseline.threadId())));
  }

  private static ModelRequestSpec requestWithEnvironmentTool(BranchSettings settings) {
    ToolBinding environmentTool =
        new ToolBinding(
            new AgentToolDefinition(
                new ToolDescriptor(
                    "fs",
                    "filesystem",
                    "fs",
                    new InputSchema("arguments", Map.of(), Set.of(), false),
                    ToolSideEffect.READ_ONLY,
                    Duration.ofSeconds(30)),
                ToolVisibility.SELECTABLE),
            EnvironmentSupport.REQUIRED,
            EnvironmentId.parse("1101"),
            "dev",
            (EnvironmentId.parse("1101")) == null ? null : "/workspace");
    return spec(
        ProviderType.OPENAI,
        new ModelDescriptor(
            id(301),
            builtinExecution(settings).modelRef(),
            builtinExecution(settings).modelRef().toString(),
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            false),
        new ModelVariant(
            builtinExecution(settings).variant(), null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        List.of(environmentTool),
        List.of());
  }
}
