package fun.fengwk.kkstudio.harness.runtime.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.RealtimeEventSink;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.harness.spi.driver.ToolDeclarationPlanner;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionLifecycle;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * {@link ToolDispatch#dispatchReadyTools} 的直接行为：同一文件键只派发第一个仍 live 的调用，其余保持等待；不同键与无键调用同时派发。
 *
 * <p>断言只看可观察结果：返回的 dispatched 标志与事务内 TOOL Work 行，不触碰 ToolInvocation 状态。
 */
class ToolDispatchTest {

  private static final BranchSettings SETTINGS =
      new BranchSettings(TestIds.id(900L), new ExecutionSelection("fake", "{}"));
  private static final Instant NOW = Instant.parse("2026-07-01T00:00:00Z");
  private static final String HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final EnvironmentId ENV = EnvironmentId.parse("901");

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
    for (Long toolId : batch.toolIds()) {
      requestApproval(store, batch, toolId);
    }
    HarnessRuntime runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(List.of(new FakeAgentDriver(() -> (TurnResolution) null))),
            () -> new CompactionConfig(20_000));

    for (Long toolId : batch.toolIds()) {
      runtime.decideTurnToolApproval(
          TurnControlCommands.approval(
              runtime,
              new ToolApprovalCommand(
                  batch.threadId(),
                  toolId,
                  ToolApprovalDecision.ALLOWED,
                  UUID.randomUUID(),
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

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rescheduleRequiresExpectedStateAttemptAndOwnership(boolean running) {
    var store = new InMemoryHarnessStore((node, env, now) -> true);
    Batch batch = seed(store, ToolSpec.bash());
    Long id = batch.toolIds().getFirst();
    dispatch(store, batch);
    var claim = claimTool(store).orElseThrow();
    startRunning(store, batch, id);
    if (!running) {
      store.transaction(
          tx -> {
            tx.threads().lock(batch.threadId()).orElseThrow();
            var tool = tx.tools().lock(id).orElseThrow();
            tx.tools().update(List.of(tool.retryReady(NOW)));
            return null;
          });
    }
    var tool = readTool(store, id);
    assertEquals(
        running ? ToolInvocationStatus.RUNNING : ToolInvocationStatus.READY, tool.status());
    var work = store.transaction(tx -> tx.work().find(claim.target()).orElseThrow());
    var writes = new ToolWorkWrites(store);
    var delay = Duration.ofSeconds(3);
    var stale =
        new ClaimedWork(
            claim.target(),
            claim.claimedWakeVersion(),
            UUID.randomUUID(),
            claim.leaseUntil(),
            claim.requiredEnvironmentId());
    if (running) {
      assertFalse(writes.rescheduleReady(claim, batch.threadId(), tool.attempt(), delay));
      assertFalse(writes.rescheduleRunning(claim, batch.threadId(), tool.attempt() - 1, delay));
      assertFalse(writes.rescheduleRunning(stale, batch.threadId(), tool.attempt(), delay));
    } else {
      assertFalse(writes.rescheduleRunning(claim, batch.threadId(), tool.attempt(), delay));
      assertFalse(writes.rescheduleReady(claim, batch.threadId(), tool.attempt() - 1, delay));
      assertFalse(writes.rescheduleReady(stale, batch.threadId(), tool.attempt(), delay));
    }
    assertEquals(work, store.transaction(tx -> tx.work().find(claim.target()).orElseThrow()));
    assertEquals(tool, readTool(store, id));
    assertTrue(
        running
            ? writes.rescheduleRunning(claim, batch.threadId(), tool.attempt(), delay)
            : writes.rescheduleReady(claim, batch.threadId(), tool.attempt(), delay));
  }

  @ParameterizedTest
  @ValueSource(strings = {"ALLOW", "APPROVED", "YOLO", "DENY", "CANCEL", "STALE"})
  void backgroundShellRegistersOnlyWhenAuthorizedAndOwned(String path) {
    var store = new InMemoryHarnessStore((node, env, now) -> true);
    Batch batch = seed(store, backgroundShell("1"));
    Long id = batch.toolIds().getFirst();
    var drivers = new DriverRegistry(List.of(new FakeAgentDriver(() -> (TurnResolution) null)));
    var gateway = mock(ToolGateway.class);
    if (path.equals("YOLO")) {
      store.transaction(
          tx -> {
            var thread = tx.threads().lock(batch.threadId()).orElseThrow();
            tx.threads().update(thread.setRootYolo(TestIds.id(25001L), NOW));
            return null;
          });
    }
    dispatch(store, batch);
    try (var scheduler = Executors.newSingleThreadScheduledExecutor();
        var processor = shellProcessor(store, gateway, drivers, scheduler)) {
      when(gateway.preflight(any(), any()))
          .thenAnswer(
              ignored -> {
                assertTrue(processor.hasActiveExecution());
                return switch (path) {
                  case "APPROVED" -> new ToolGateway.Ask("needs approval", null);
                  case "DENY" -> new ToolGateway.Deny(
                      new ToolInvocationError("DENIED", "not allowed"));
                  case "CANCEL" -> {
                    assertTrue(processor.cancel(id));
                    yield new ToolGateway.Allow();
                  }
                  case "STALE" -> {
                    store.setNow(NOW.plusSeconds(301));
                    claimTool(store).orElseThrow();
                    yield new ToolGateway.Allow();
                  }
                  default -> new ToolGateway.Allow();
                };
              });
      var expected =
          switch (path) {
            case "CANCEL" -> ProcessResult.RESCHEDULED;
            case "STALE" -> ProcessResult.LOST_OWNERSHIP;
            default -> ProcessResult.TERMINATED;
          };
      assertEquals(expected, processor.process(claimTool(store).orElseThrow()));
      if (path.equals("APPROVED")) {
        assertEquals(ToolInvocationStatus.WAITING_APPROVAL, readTool(store, id).status());
        assertTrue(store.transaction(tx -> tx.shellJobs().find(id)).isEmpty());
        var runtime = new HarnessRuntime(store, drivers, () -> new CompactionConfig(20_000));
        runtime.decideTurnToolApproval(
            TurnControlCommands.approval(
                runtime,
                new ToolApprovalCommand(
                    batch.threadId(), id, ToolApprovalDecision.ALLOWED, UUID.randomUUID(), null)));
        assertEquals(ProcessResult.TERMINATED, processor.process(claimTool(store).orElseThrow()));
      }
      assertFalse(processor.hasActiveExecution());
      verify(gateway, never()).admit(any());
      if (path.equals("YOLO")) {
        verify(gateway, never()).preflight(any(), any());
      } else {
        verify(gateway).preflight(any(), any());
      }
      var job = store.transaction(tx -> tx.shellJobs().find(id));
      var jobWork = store.transaction(tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, id)));
      switch (path) {
        case "CANCEL", "STALE", "DENY" -> {
          assertTrue(job.isEmpty());
          assertTrue(jobWork.isEmpty());
          var tool = readTool(store, id);
          assertEquals(
              path.equals("DENY") ? ToolInvocationStatus.FAILED : ToolInvocationStatus.READY,
              tool.status());
          assertEquals(0, tool.attempt());
        }
        default -> {
          assertEquals(NOW.plusSeconds(1), job.orElseThrow().deadlineAt());
          assertEquals(ENV, jobWork.orElseThrow().requiredEnvironmentId());
          assertEquals(ToolInvocationStatus.SUCCEEDED, readTool(store, id).status());
          assertTrue(claimTool(store).isEmpty());
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"0", "-1", "86401", "1.5", "1.0", "\"1\"", "null", "18446744073709551617"})
  void invalidBackgroundTimeoutFailsDeclarationAndCompletesReadyWork(String timeout) {
    var store = new InMemoryHarnessStore((node, env, now) -> true);
    var batch = seed(store, backgroundShell(timeout));
    Long id = batch.toolIds().getFirst();
    var tool = readTool(store, id);
    var declaration = new ToolDeclarationPlanner().plan(tool.call(), List.of(tool.binding()));
    assertFalse(declaration.valid());
    assertEquals("INVALID_TOOL_ARGUMENTS", declaration.error().kind());

    dispatch(store, batch);
    var gateway = mock(ToolGateway.class);
    var drivers = new DriverRegistry(List.of(new FakeAgentDriver(() -> (TurnResolution) null)));
    try (var scheduler = Executors.newSingleThreadScheduledExecutor();
        var processor = shellProcessor(store, gateway, drivers, scheduler)) {
      var claim = claimTool(store).orElseThrow();
      assertEquals(ProcessResult.TERMINATED, processor.process(claim));
      var failed = readTool(store, id);
      assertEquals(ToolInvocationStatus.FAILED, failed.status());
      assertEquals(declaration.error(), failed.error());
      assertEquals(0, failed.attempt());
      assertTrue(store.transaction(tx -> tx.shellJobs().find(id)).isEmpty());
      store.setNow(NOW.plusSeconds(301));
      assertTrue(claimTool(store).isEmpty());
      assertEquals(ProcessResult.LOST_OWNERSHIP, processor.process(claim));
      assertEquals(failed, readTool(store, id));
      verify(gateway, never()).preflight(any(), any());
      verify(gateway, never()).admit(any());
    }
  }

  private static ToolProcessor shellProcessor(
      InMemoryHarnessStore store,
      ToolGateway gateway,
      DriverRegistry drivers,
      ScheduledExecutorService scheduler) {
    return new ToolProcessor(
        store,
        gateway,
        mock(RealtimeEventSink.class),
        new ToolProcessorConfig(
            () -> new ProcessorLeaseConfig(Duration.ofMinutes(5), Duration.ofMinutes(1)),
            () -> {
              throw new AssertionError("background dispatch must not retry execution");
            },
            () -> Duration.ofSeconds(1),
            () -> Duration.ofSeconds(1),
            Duration.ofMinutes(10)),
        Clock.fixed(NOW, ZoneOffset.UTC),
        scheduler,
        Runnable::run,
        mock(LocalExecutionLifecycle.class),
        mock(ExecutionExitConfirmer.class),
        mock(ToolResultHistoryMaterializer.class),
        drivers,
        (identity, request) -> Optional.empty());
  }

  private static Optional<ClaimedWork> claimTool(InMemoryHarnessStore store) {
    return store.transaction(
        tx ->
            tx.work()
                .claimNext(
                    WorkTargetType.TOOL,
                    UUID.randomUUID(),
                    Duration.ofMinutes(5),
                    UUID.randomUUID()));
  }

  private static ToolInvocation readTool(InMemoryHarnessStore store, Long id) {
    return store.transaction(tx -> tx.tools().find(id).orElseThrow());
  }

  private static ToolSpec backgroundShell(String timeout) {
    return new ToolSpec(
        "shell",
        "{\"command\":\"true\",\"background\":true,\"timeout_seconds\":" + timeout + "}",
        EnvironmentSupport.REQUIRED,
        true);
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

  private record Batch(Long threadId, Long assistantEntryId, List<Long> toolIds) {}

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
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long turnStartEntryId = tx.nextId();
          Long threadId = tx.nextId();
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
                  null,
                  ThreadExecutionControl.RUNNABLE,
                  0L,
                  1L,
                  0L,
                  NOW,
                  NOW);
          tx.threads().insert(thread);
          Long userEntryId = tx.nextId();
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
          Long assistantEntryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistantEntryId, sessionId, userEntryId, assistantPayload(specs), NOW));
          tx.threads().update(thread.advanceHead(assistantEntryId, NOW));
          List<Long> toolIds = new ArrayList<>();
          List<ToolInvocation> invocations = new ArrayList<>();
          for (int i = 0; i < specs.length; i++) {
            Long toolId = tx.nextId();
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
      Long toolId,
      Long threadId,
      Long turnStartEntryId,
      Long assistantEntryId,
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
        NOW,
        null);
  }

  private static ToolBinding binding(ToolSpec spec) {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            spec.toolName(),
            "description of " + spec.toolName(),
            spec.toolName(),
            new InputSchema(
                "arguments",
                spec.toolName().equals("shell")
                    ? Map.of("command", new StringSchema("command"))
                    : Map.of("path", new StringSchema("path")),
                Set.of(),
                false),
            ToolSideEffect.NON_IDEMPOTENT,
            Duration.ofSeconds(30));
    AgentToolDefinition definition = new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE);
    return new ToolBinding(
        definition,
        spec.environmentSupport(),
        spec.boundEnvironment() ? ENV : null,
        spec.boundEnvironment() ? "dev" : null,
        (spec.boundEnvironment() ? ENV : null) == null ? null : "/workspace");
  }

  private static String callId(int callIndex) {
    return "call-" + callIndex;
  }

  private static void requestApproval(InMemoryHarnessStore store, Batch batch, Long toolId) {
    store.transaction(
        tx -> {
          tx.threads().lock(batch.threadId()).orElseThrow();
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          tx.tools().update(List.of(tool.requestApproval("needs approval", null, NOW)));
          return null;
        });
  }

  private static void approve(InMemoryHarnessStore store, Batch batch, Long toolId) {
    store.transaction(
        tx -> {
          tx.threads().lock(batch.threadId()).orElseThrow();
          ToolInvocation tool = tx.tools().lock(toolId).orElseThrow();
          tx.tools().update(List.of(tool.markApprovalNotRequired(NOW)));
          return null;
        });
  }

  private static void startRunning(InMemoryHarnessStore store, Batch batch, Long toolId) {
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

  private static void cancel(InMemoryHarnessStore store, Batch batch, Long toolId) {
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
