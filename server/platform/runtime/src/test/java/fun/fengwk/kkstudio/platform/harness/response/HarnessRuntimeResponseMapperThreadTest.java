package fun.fengwk.kkstudio.platform.harness.response;

import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.NOW;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.id;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.idText;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.modelSnapshot;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.snapshot;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.toolSnapshot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.ThreadTreeNode;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.UnconfirmedExecution;
import fun.fengwk.kkstudio.harness.api.generation.GenerationStatus;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class HarnessRuntimeResponseMapperThreadTest {
  private static final UUID AGENT_ID = new UUID(0L, 4242L);

  @Test
  void webEntrySettingsFollowWhitelistAndDefaultToEmpty() {
    BranchSettings settings =
        new BranchSettings(
            AGENT_ID,
            new ExecutionSelection(
                "local", "{\"model\":\"m\",\"effort\":\"high\",\"token\":\"secret\"}"));
    Entry entry =
        new Entry(
            id(501),
            id(502),
            id(500),
            new SettingsPayload(settings, id(502)),
            Instant.parse("2026-01-01T00:00:00Z"));
    var lookup =
        new HarnessResponseCatalog.Lookup(
            Map.of(AGENT_ID, "assistant"),
            Map.of(),
            Map.of(),
            Map.of(
                settings,
                new HarnessResponseCatalog.BranchView(
                    "local", "Local Model", null, "Local Model", null)),
            driver -> "local".equals(driver) ? Set.of("model") : Set.of());

    var projected =
        HarnessRuntimeResponseMapper.toEntryDto(entry, null, lookup).getPayload().path("settings");
    assertEquals("Local Model", projected.path("execution").path("modelName").asString());
    assertEquals("m", projected.path("execution").path("settings").path("model").asString());
    assertTrue(projected.path("execution").path("settings").path("effort").isMissingNode());
    assertTrue(projected.path("execution").path("settings").path("token").isMissingNode());

    var failClosed =
        HarnessRuntimeResponseMapper.toEntryDto(entry, null, HarnessResponseCatalog.Lookup.empty())
            .getPayload()
            .path("settings")
            .path("execution")
            .path("settings");
    assertTrue(failClosed.isObject() && failClosed.isEmpty());
  }

  @Test
  void projectsThreadIdentityAndSettings() {
    // Thread cursor、version、时间与 branch settings 必须来自同一 snapshot。
    ThreadSnapshot snapshot = HarnessRuntimeTestFixtures.idleSnapshot();
    BranchSettings settings = snapshot.entryState().baseSettings();
    HarnessThreadDTO dto =
        HarnessRuntimeResponseMapper.toThreadDto(
            snapshot,
            new HarnessResponseCatalog.Lookup(
                Map.of(HarnessRuntimeTestFixtures.DEFAULT_AGENT_ID, "default-assistant"),
                Map.of(),
                Map.of(),
                Map.of(
                    settings,
                    new HarnessResponseCatalog.BranchView(
                        "builtin", "gpt-5", "default", "gpt-5", 128000)),
                driver -> Set.of("modelId", "variant")));

    assertEquals(idText(1), dto.getThreadId());
    assertEquals("thread", dto.getName());
    assertEquals(idText(1), dto.getSessionId());
    // 根 Thread 没有执行父关系：DTO 必须显式 null 而不是空串。
    assertNull(dto.getParentThreadId());
    assertEquals(idText(1), dto.getHeadEntryId());
    assertEquals(3L, dto.getVersion());
    // 根 Thread 是自身的执行根并携带自己的 YOLO 开关。
    assertEquals(dto.getThreadId(), dto.getRootThreadId());
    assertTrue(dto.isYoloEnabled());
    assertEquals("default-assistant", dto.getBranchSettings().getAgentName());
    assertEquals("gpt-5", dto.getBranchSettings().getModelName());
    assertEquals("default", dto.getBranchSettings().getVariant());
    assertEquals("gpt-5", dto.getBranchSettings().getExecution().getModelName());
    assertEquals(128000, dto.getContextWindow());
    assertEquals("builtin", dto.getBranchSettings().getExecution().getDriver());
    assertEquals(
        UUID.nameUUIDFromBytes("gpt-5".getBytes(StandardCharsets.UTF_8)).toString(),
        dto.getBranchSettings().getExecution().getSettings().get("modelId").stringValue());
    assertEquals(
        "default",
        dto.getBranchSettings().getExecution().getSettings().get("variant").stringValue());
    assertEquals(NOW, dto.getCreatedAt());
    assertEquals(NOW, dto.getUpdatedAt());
    assertEquals(ThreadExecutionControl.RUNNABLE, dto.getExecutionControl());
  }

  @Test
  void projectsEveryReachableRuntimeStatusFromThreadSnapshot() {
    // 测试意图：对外状态严格收敛为四态（RUNNING / EXIT_PENDING / WAITING / IDLE），与持久 executionControl 正交。
    ThreadSnapshot idle = HarnessRuntimeTestFixtures.idleSnapshot();
    ThreadSnapshot waiting =
        snapshot(
            idle.thread(),
            new EntryPath(List.of(HarnessRuntimeTestFixtures.rootEntry())),
            List.of(),
            null,
            List.of(),
            List.of(),
            List.of(),
            ThreadRuntimeStatus.WAITING,
            null,
            List.of());
    ThreadSnapshot running = modelSnapshot(GenerationStatus.RUNNING);
    ThreadSnapshot exitPending =
        snapshot(
            idle.thread(),
            new EntryPath(List.of(HarnessRuntimeTestFixtures.rootEntry())),
            List.of(),
            null,
            List.of(),
            List.of(),
            List.of(
                new UnconfirmedExecution(
                    id(70), ExecutionExitKind.TOOL, NOW, null, null, idle.thread().version())),
            ThreadRuntimeStatus.EXIT_PENDING,
            null,
            List.of());

    Map<ThreadRuntimeStatus, ThreadSnapshot> cases = new LinkedHashMap<>();
    cases.put(ThreadRuntimeStatus.IDLE, idle);
    cases.put(ThreadRuntimeStatus.EXIT_PENDING, exitPending);
    cases.put(ThreadRuntimeStatus.WAITING, waiting);
    cases.put(ThreadRuntimeStatus.RUNNING, running);
    assertEquals(Set.of(ThreadRuntimeStatus.values()), cases.keySet());

    for (Map.Entry<ThreadRuntimeStatus, ThreadSnapshot> entry : cases.entrySet()) {
      HarnessThreadDTO dto =
          HarnessRuntimeResponseMapper.toThreadDto(
              entry.getValue(), HarnessResponseCatalog.Lookup.empty());
      assertEquals(entry.getKey(), dto.getStatus());
      assertEquals(ThreadExecutionControl.RUNNABLE, dto.getExecutionControl());
    }

    HarnessThreadDTO terminalTool =
        HarnessRuntimeResponseMapper.toThreadDto(
            toolSnapshot(ToolInvocationStatus.FAILED), HarnessResponseCatalog.Lookup.empty());
    assertEquals(ThreadRuntimeStatus.RUNNING, terminalTool.getStatus());
    assertEquals(ThreadExecutionControl.RUNNABLE, terminalTool.getExecutionControl());
  }

  @Test
  void projectsIdleParentAndQueuedThreadStatusFromSnapshot() {
    // 无本地工作和未完成直接委派时为 IDLE；执行父关系本身不代表仍有任务。
    ThreadSnapshot parent = HarnessRuntimeTestFixtures.idleParentSnapshot(id(2));
    HarnessThreadDTO parentDto =
        HarnessRuntimeResponseMapper.toThreadDto(parent, HarnessResponseCatalog.Lookup.empty());
    assertEquals(ThreadRuntimeStatus.IDLE, parentDto.getStatus());
    assertEquals(ThreadExecutionControl.RUNNABLE, parentDto.getExecutionControl());
    // 同一快照必须同时暴露不可变执行父关系，供前端展示执行树而不混入 Session 对话历史。
    assertEquals(idText(2), parentDto.getParentThreadId());

    // 已有接受但尚未被消费的命令同样是"工作尚未结束"：待启动 RUNNING，且不是 IDLE。
    ThreadSnapshot queued = HarnessRuntimeTestFixtures.queuedSnapshot();
    HarnessThreadDTO queuedDto =
        HarnessRuntimeResponseMapper.toThreadDto(queued, HarnessResponseCatalog.Lookup.empty());
    assertEquals(ThreadRuntimeStatus.RUNNING, queuedDto.getStatus());
    assertEquals(ThreadExecutionControl.RUNNABLE, queuedDto.getExecutionControl());
    // 根 Thread 的父关系必须显式 null（不是空串），前端据此判断执行树根。
    assertNull(queuedDto.getParentThreadId());
  }

  /** 关系树投影沿用快照状态与计数，不向未结束节点伪造成功。 */
  @Test
  void projectsTreeNodesFromRuntimeSnapshots() {
    ThreadTreeNode parent =
        new ThreadTreeNode(
            HarnessRuntimeTestFixtures.idleParentSnapshot(id(2)).thread(),
            new BranchSettings(
                AGENT_ID,
                BuiltinExecution.of(
                    UUID.nameUUIDFromBytes("gpt-5".getBytes(StandardCharsets.UTF_8)), "default")),
            ThreadRuntimeStatus.IDLE,
            null,
            new EntryPathMetrics(0, 0));
    ThreadTreeNode continuing =
        new ThreadTreeNode(
            HarnessRuntimeTestFixtures.continuationPendingSnapshot(id(3)).thread(),
            new BranchSettings(
                AGENT_ID,
                BuiltinExecution.of(
                    UUID.nameUUIDFromBytes("gpt-5".getBytes(StandardCharsets.UTF_8)), "default")),
            ThreadRuntimeStatus.RUNNING,
            null,
            new EntryPathMetrics(1, 0));
    List<HarnessThreadTreeNodeDTO> nodes =
        HarnessRuntimeResponseMapper.toThreadTreeDtos(
            List.of(parent, continuing),
            new HarnessResponseCatalog.Lookup(
                Map.of(AGENT_ID, "demo-agent"),
                Map.of(),
                Map.of(),
                Map.of(
                    parent.branchSettings(),
                    new HarnessResponseCatalog.BranchView(
                        "builtin", "gpt-5", "default", "gpt-5", 128000)),
                driver -> Set.of("modelId", "variant")));

    assertEquals(2, nodes.size());
    HarnessThreadTreeNodeDTO node = nodes.get(0);
    assertEquals(id(1).toString(), node.getThreadId());
    assertEquals(id(2).toString(), node.getParentThreadId());
    assertEquals(parent.thread().name(), node.getName());
    assertEquals("demo-agent", node.getAgentName());
    assertEquals("gpt-5", node.getModelName());
    assertEquals("default", node.getVariant());
    assertEquals("gpt-5", node.getExecution().getModelName());
    assertEquals("builtin", node.getExecution().getDriver());
    assertEquals(
        UUID.nameUUIDFromBytes("gpt-5".getBytes(StandardCharsets.UTF_8)).toString(),
        node.getExecution().getSettings().get("modelId").stringValue());
    assertEquals("default", node.getExecution().getSettings().get("variant").stringValue());
    assertEquals(ThreadRuntimeStatus.IDLE, node.getStatus());
    assertEquals(ThreadExecutionControl.RUNNABLE, node.getExecutionControl());
    assertEquals(0, node.getTurnCount());
    assertEquals(0, node.getToolCallCount());
    assertNull(node.getOutcome());
    assertEquals(parent.thread().updatedAt(), node.getUpdatedAt());
    assertEquals(ThreadRuntimeStatus.RUNNING, nodes.get(1).getStatus());
    assertEquals(ThreadExecutionControl.RUNNABLE, nodes.get(1).getExecutionControl());
    assertEquals(1, nodes.get(1).getTurnCount());
    assertNull(nodes.get(1).getOutcome());
    assertEquals(continuing.thread().updatedAt(), nodes.get(1).getUpdatedAt());
  }

  @Test
  void treeNodesProjectExitPendingWithoutFabricatingOutcome() {
    // 测试意图：执行树节点能把未确认退出投影为 EXIT_PENDING，非 IDLE 不伪造 outcome。
    ThreadTreeNode exitPending =
        new ThreadTreeNode(
            HarnessRuntimeTestFixtures.completedTurnSnapshot(id(3)).thread(),
            new BranchSettings(
                AGENT_ID,
                BuiltinExecution.of(
                    UUID.nameUUIDFromBytes("gpt-5".getBytes(StandardCharsets.UTF_8)), "default")),
            ThreadRuntimeStatus.EXIT_PENDING,
            null,
            new EntryPathMetrics(1, 0));
    HarnessThreadTreeNodeDTO node =
        HarnessRuntimeResponseMapper.toThreadTreeDtos(
                List.of(exitPending), HarnessResponseCatalog.Lookup.empty())
            .getFirst();
    assertEquals(ThreadRuntimeStatus.EXIT_PENDING, node.getStatus());
    assertNull(node.getOutcome());
  }

  @Test
  void treeNodeWithWaitingLocalTurnEndDoesNotExposeCompletedOutcome() {
    // 测试意图：tree 非 IDLE outcome 不得声明 COMPLETED；子任务未完成时 WAITING 且 outcome 必须为 null。
    ThreadTreeNode waitingWithTurnEnd =
        new ThreadTreeNode(
            HarnessRuntimeTestFixtures.completedTurnSnapshot(id(3)).thread(),
            new BranchSettings(
                AGENT_ID,
                BuiltinExecution.of(
                    UUID.nameUUIDFromBytes("gpt-5".getBytes(StandardCharsets.UTF_8)), "default")),
            ThreadRuntimeStatus.WAITING,
            null,
            new EntryPathMetrics(1, 0));
    List<HarnessThreadTreeNodeDTO> nodes =
        HarnessRuntimeResponseMapper.toThreadTreeDtos(
            List.of(waitingWithTurnEnd), HarnessResponseCatalog.Lookup.empty());
    assertEquals(ThreadRuntimeStatus.WAITING, nodes.getFirst().getStatus());
    assertNull(nodes.getFirst().getOutcome());
  }
}
