package fun.fengwk.kkstudio.harness.runtime.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * {@link ToolDispatch#dispatchReadyTools} 的直接行为：同一文件键只派发第一个仍 live 的调用，其余保持等待；不同键与无键调用同时派发。
 *
 * <p>断言只看可观察结果：返回的 dispatched 标志与事务内 TOOL Work 行，不触碰 ToolInvocation 状态。
 */
class ToolDispatchTest {

  private static final BranchSettings SETTINGS =
      new BranchSettings("agent", new ExecutionSelection("fake", "{}"));
  private static final Instant NOW = Instant.parse("2026-07-01T00:00:00Z");
  private static final String HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final int CONTEXT_WINDOW = 100_000;

  /** 测试意图：同键 sibling 只有 callIndex 最小的 live 调用派发，后者必须等前序结束。 */
  @Test
  void onlyTheFirstLiveCallOfTheSameFileKeyIsDispatched() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Batch batch = seed(store, ToolSpec.edit("/repo/a.txt"), ToolSpec.edit("/repo/a.txt"));

    Dispatch dispatch = dispatch(store, batch);

    assertTrue(dispatch.dispatched());
    assertEquals(List.of(0), dispatch.callIndexes());
  }

  @Test
  void relativeAndAbsoluteMutationsShareOneDispatchSlot() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Batch batch = seed(store, ToolSpec.edit("/workspace/a.txt"), ToolSpec.write("sub/../a.txt"));
    Dispatch dispatch = dispatch(store, batch);
    assertEquals(List.of(0), dispatch.callIndexes());
  }

  /** 测试意图：不同文件键互不互斥，无键调用进入即派发，一次调用可同时派发多条 Work。 */
  @Test
  void differentKeysAndUnkeyedCallsAreDispatchedTogether() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Batch batch =
        seed(store, ToolSpec.edit("/repo/a.txt"), ToolSpec.edit("/repo/b.txt"), ToolSpec.bash());

    Dispatch dispatch = dispatch(store, batch);

    assertTrue(dispatch.dispatched());
    assertEquals(List.of(0, 1, 2), dispatch.callIndexes());
  }

  /** 测试意图：同键第一个调用仍在等审批时后序调用不得越过它，整个键保持未派发。 */
  @Test
  void approvalWaitingHeadKeepsLaterSameKeyCallsWaiting() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Batch batch = seed(store, ToolSpec.edit("/repo/a.txt"), ToolSpec.edit("/repo/a.txt"));
    requestApproval(store, batch, batch.toolIds().get(0));

    Dispatch dispatch = dispatch(store, batch);

    assertFalse(dispatch.dispatched());
    assertEquals(List.of(), dispatch.callIndexes());
  }

  /** 测试意图：同键第一个调用已进入 RUNNING（attempt&gt;0）时同样占住键位，后序 READY 调用保持等待。 */
  @Test
  void runningHeadKeepsLaterSameKeyCallsWaiting() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Batch batch = seed(store, ToolSpec.edit("/repo/a.txt"), ToolSpec.edit("/repo/a.txt"));
    startRunning(store, batch, batch.toolIds().get(0));

    Dispatch dispatch = dispatch(store, batch);

    assertFalse(dispatch.dispatched());
    assertEquals(List.of(), dispatch.callIndexes());
  }

  /** 测试意图：同键第一个调用已进入 terminal 时键位让给下一个 live 调用，文件变更因此继续串行推进。 */
  @Test
  void terminalHeadReleasesTheKeyForTheNextSameKeyCall() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Batch batch = seed(store, ToolSpec.edit("/repo/a.txt"), ToolSpec.edit("/repo/a.txt"));
    cancel(store, batch, batch.toolIds().get(0));

    Dispatch dispatch = dispatch(store, batch);

    assertTrue(dispatch.dispatched());
    assertEquals(List.of(1), dispatch.callIndexes());
  }

  /** 测试意图：已带 preflight approval 的 READY 头不是派发候选，同键后序调用继续等待。 */
  @Test
  void readyHeadCarryingPreflightApprovalIsNotDispatched() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Batch batch = seed(store, ToolSpec.edit("/repo/a.txt"), ToolSpec.edit("/repo/a.txt"));
    approve(store, batch, batch.toolIds().get(0));

    Dispatch dispatch = dispatch(store, batch);

    assertFalse(dispatch.dispatched());
    assertEquals(List.of(), dispatch.callIndexes());
  }

  /** 测试意图：已有 TOOL Work 的键不再重复请求，重复派发不推进 wakeVersion。 */
  @Test
  void alreadyRequestedFileKeyIsNotRequestedTwice() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Batch batch = seed(store, ToolSpec.edit("/repo/a.txt"), ToolSpec.edit("/repo/a.txt"));
    assertEquals(List.of(0), dispatch(store, batch).callIndexes());

    Dispatch repeated = dispatch(store, batch);

    assertFalse(repeated.dispatched());
    assertEquals(List.of(0), repeated.callIndexes());
    assertEquals(1L, repeated.works().get(0).wakeVersion());
  }

  /**
   * 测试意图：REQUIRED 文件工具及本地路径的 ROUTED read 均冻结 requiredEnvironmentId；resource:// 读取、缺失/非法参数与未绑定环境的
   * read 保持无 requiredEnvironmentId，以便平台直接读取或本地快速拒绝。
   */
  @Test
  void routesRequiredToolsAndLocalReadToEnvironmentWhileKeepingResourceAndInvalidReadUnbound() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Batch batch =
        seed(
            store,
            ToolSpec.write("/repo/a.txt"),
            ToolSpec.edit("/repo/b.txt"),
            ToolSpec.grep("/repo"),
            ToolSpec.find("/repo"),
            ToolSpec.read("/repo/local.txt", true),
            ToolSpec.read("resource://files/11111111-2222-3333-4444-555555555555", true),
            ToolSpec.readRaw("{\"path\":123}", true),
            ToolSpec.readRaw("{}", true),
            ToolSpec.read("/repo/unbound.txt", false));

    Dispatch dispatch = dispatch(store, batch);

    assertTrue(dispatch.dispatched());
    assertEquals(ENV, dispatch.works().get(0).requiredEnvironmentId());
    assertEquals(ENV, dispatch.works().get(1).requiredEnvironmentId());
    assertEquals(ENV, dispatch.works().get(2).requiredEnvironmentId());
    assertEquals(ENV, dispatch.works().get(3).requiredEnvironmentId());
    assertEquals(ENV, dispatch.works().get(4).requiredEnvironmentId());
    assertNull(dispatch.works().get(5).requiredEnvironmentId());
    assertNull(dispatch.works().get(6).requiredEnvironmentId());
    assertNull(dispatch.works().get(7).requiredEnvironmentId());
    assertNull(dispatch.works().get(8).requiredEnvironmentId());
  }

  /** 测试意图：人工批准恢复 TOOL Work 时与首次派发使用同一环境路由规则。 */
  @Test
  void approvalAllowancePreservesEnvironmentRoutingForLocalReadAndOmitsItForResourceRead() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    Batch batch =
        seed(
            store,
            ToolSpec.read("/repo/local.txt", true),
            ToolSpec.read("resource://files/11111111-2222-3333-4444-555555555555", true),
            ToolSpec.write("/repo/out.txt"));
    for (UUID toolId : batch.toolIds()) {
      requestApproval(store, batch, toolId);
    }
    HarnessRuntime runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(List.of(new FakeAgentDriver(() -> (TurnResolution) null))),
            () -> new CompactionConfig(20_000));

    for (UUID toolId : batch.toolIds()) {
      runtime.decideTurnToolApproval(
          TurnControlCommands.approval(
              runtime,
              new ToolApprovalCommand(
                  batch.threadId(),
                  toolId,
                  ToolApprovalDecision.ALLOWED,
                  UUID.randomUUID(),
                  "reviewer",
                  null)));
    }

    assertEquals(
        ENV,
        store
            .transaction(
                tx -> tx.work().find(new WorkTarget(WorkTargetType.TOOL, batch.toolIds().get(0))))
            .orElseThrow()
            .requiredEnvironmentId());
    assertNull(
        store
            .transaction(
                tx -> tx.work().find(new WorkTarget(WorkTargetType.TOOL, batch.toolIds().get(1))))
            .orElseThrow()
            .requiredEnvironmentId());
    assertEquals(
        ENV,
        store
            .transaction(
                tx -> tx.work().find(new WorkTarget(WorkTargetType.TOOL, batch.toolIds().get(2))))
            .orElseThrow()
            .requiredEnvironmentId());
  }

  private record Dispatch(
      boolean dispatched, List<Integer> callIndexes, Map<Integer, Work> works) {}

  /** read 按 ROUTED 冻结环境，write/edit/grep/find/bash 按 REQUIRED 冻结环境。 */
  private record ToolSpec(
      String toolName,
      String argumentsJson,
      EnvironmentSupport environmentSupport,
      boolean boundEnvironment) {

    static ToolSpec edit(String path) {
      return new ToolSpec("edit", "{\"path\":\"" + path + "\"}", EnvironmentSupport.REQUIRED, true);
    }

    static ToolSpec write(String path) {
      return new ToolSpec(
          "write", "{\"path\":\"" + path + "\"}", EnvironmentSupport.REQUIRED, true);
    }

    static ToolSpec grep(String path) {
      return new ToolSpec("grep", "{\"path\":\"" + path + "\"}", EnvironmentSupport.REQUIRED, true);
    }

    static ToolSpec find(String path) {
      return new ToolSpec("find", "{\"path\":\"" + path + "\"}", EnvironmentSupport.REQUIRED, true);
    }

    static ToolSpec read(String path, boolean boundEnvironment) {
      return readRaw("{\"path\":\"" + path + "\"}", boundEnvironment);
    }

    static ToolSpec readRaw(String argumentsJson, boolean boundEnvironment) {
      return new ToolSpec("read", argumentsJson, EnvironmentSupport.ROUTED, boundEnvironment);
    }

    static ToolSpec bash() {
      return new ToolSpec("bash", "{}", EnvironmentSupport.REQUIRED, true);
    }
  }

  private record Batch(UUID threadId, UUID assistantEntryId, List<UUID> toolIds) {}

  private static Dispatch dispatch(InMemoryHarnessStore store, Batch batch) {
    return store.transaction(
        tx -> {
          tx.threads().lock(batch.threadId()).orElseThrow();
          List<ToolInvocation> siblings = tx.tools().loadByAssistantEntry(batch.assistantEntryId());
          boolean dispatched = ToolDispatch.dispatchReadyTools(tx, siblings.reversed());
          List<Integer> callIndexes = new ArrayList<>();
          Map<Integer, Work> works = new HashMap<>();
          for (ToolInvocation invocation : siblings) {
            tx.work()
                .find(new WorkTarget(WorkTargetType.TOOL, invocation.id()))
                .ifPresent(
                    work -> {
                      callIndexes.add(invocation.callIndex());
                      works.put(invocation.callIndex(), work);
                    });
          }
          return new Dispatch(dispatched, List.copyOf(callIndexes), Map.copyOf(works));
        });
  }

  private static Batch seed(InMemoryHarnessStore store, ToolSpec... specs) {
    store.setNow(NOW);
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID turnStartEntryId = tx.nextId();
          UUID threadId = tx.nextId();
          tx.sessions().insert(new Session(sessionId, "session-" + sessionId, NOW));
          tx.entries()
              .insert(new Entry(rootEntryId, sessionId, null, new RootPayload(SETTINGS), NOW));
          tx.entries()
              .insert(
                  new Entry(
                      turnStartEntryId,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(
                          TurnStartReason.INPUT,
                          SETTINGS,
                          threadId,
                          CONTEXT_WINDOW,
                          16_384,
                          null,
                          null,
                          null,
                          TurnControlCommands.identity(
                              turnStartEntryId, threadId, rootEntryId, SETTINGS)),
                      NOW));
          ThreadState thread =
              new ThreadState(
                  threadId,
                  sessionId,
                  null,
                  turnStartEntryId,
                  HASH,
                  "main",
                  threadId,
                  null,
                  ThreadKind.USER,
                  ThreadConstraints.NONE,
                  ThreadExecutionControl.RUNNABLE,
                  0L,
                  1L,
                  0L,
                  NOW,
                  NOW);
          tx.threads().insert(thread);
          UUID userEntryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      userEntryId,
                      sessionId,
                      turnStartEntryId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.USER, List.of(new TextMessageContent("run tools"))),
                          null,
                          null),
                      NOW));
          UUID assistantEntryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistantEntryId, sessionId, userEntryId, assistantPayload(specs), NOW));
          tx.threads().update(thread.advanceHead(assistantEntryId, NOW));
          List<UUID> toolIds = new ArrayList<>();
          List<ToolInvocation> invocations = new ArrayList<>();
          for (int i = 0; i < specs.length; i++) {
            UUID toolId = tx.nextId();
            toolIds.add(toolId);
            invocations.add(
                invocation(toolId, threadId, turnStartEntryId, assistantEntryId, i, specs[i]));
          }
          tx.tools().insert(invocations);
          return new Batch(threadId, assistantEntryId, List.copyOf(toolIds));
        });
  }

  private static MessagePayload assistantPayload(ToolSpec[] specs) {
    List<AgentMessageContent> contents = new ArrayList<>();
    contents.add(new TextMessageContent("dispatching tools"));
    for (int i = 0; i < specs.length; i++) {
      contents.add(
          new ToolCallMessageContent(
              callId(i), specs[i].toolName(), specs[i].toolName(), specs[i].argumentsJson()));
    }
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.ASSISTANT, contents),
        new AssistantMessageMetadata(
            GenerationStopReason.COMPLETE, new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
        null);
  }

  private static ToolInvocation invocation(
      UUID toolId,
      UUID threadId,
      UUID turnStartEntryId,
      UUID assistantEntryId,
      int callIndex,
      ToolSpec spec) {
    return new ToolInvocation(
        toolId,
        threadId,
        turnStartEntryId,
        assistantEntryId,
        callIndex,
        new ToolCall(callId(callIndex), spec.toolName(), spec.argumentsJson()),
        binding(spec),
        ToolInvocationStatus.READY,
        0,
        null,
        null,
        null,
        NOW,
        NOW);
  }

  private static ToolBinding binding(ToolSpec spec) {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            spec.toolName(),
            "description of " + spec.toolName(),
            spec.toolName(),
            new InputSchema("arguments", Map.of("path", new StringSchema("path")), Set.of(), false),
            ToolSideEffect.NON_IDEMPOTENT,
            Duration.ofSeconds(30));
    AgentToolDefinition definition = new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE);
    ContributorBinding contributor =
        new ContributorBinding("builtin", spec.toolName().replace('_', '-'));
    return new ToolBinding(
        definition,
        contributor,
        spec.environmentSupport(),
        spec.boundEnvironment() ? ENV : null,
        spec.boundEnvironment() ? "dev" : null,
        (spec.boundEnvironment() ? ENV : null) == null ? null : "/workspace");
  }

  private static String callId(int callIndex) {
    return "call-" + callIndex;
  }

  private static void requestApproval(InMemoryHarnessStore store, Batch batch, UUID toolId) {
    store.transaction(
        tx -> {
          tx.threads().lock(batch.threadId()).orElseThrow();
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          tx.tools().update(List.of(tool.requestApproval("needs approval", null, NOW)));
          return null;
        });
  }

  private static void approve(InMemoryHarnessStore store, Batch batch, UUID toolId) {
    store.transaction(
        tx -> {
          tx.threads().lock(batch.threadId()).orElseThrow();
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          tx.tools().update(List.of(tool.markApprovalNotRequired(NOW)));
          return null;
        });
  }

  private static void startRunning(InMemoryHarnessStore store, Batch batch, UUID toolId) {
    store.transaction(
        tx -> {
          tx.threads().lock(batch.threadId()).orElseThrow();
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation preflighted = tool.markApprovalNotRequired(NOW);
          tx.tools().update(List.of(preflighted));
          tx.tools().update(List.of(preflighted.markRunning(NOW)));
          return null;
        });
  }

  private static void cancel(InMemoryHarnessStore store, Batch batch, UUID toolId) {
    store.transaction(
        tx -> {
          tx.threads().lock(batch.threadId()).orElseThrow();
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          tx.tools()
              .update(List.of(tool.cancel(new ToolInvocationError("STOPPED", "cancelled"), NOW)));
          return null;
        });
  }
}
