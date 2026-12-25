package fun.fengwk.kkstudio.platform.harness.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.FileTool;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentConfig;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentConfigProvider;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentRunner;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.TaskTool;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.agenttask.AgentTaskService;
import fun.fengwk.kkstudio.platform.harness.admission.HarnessExecutionAdmissionProperties;
import fun.fengwk.kkstudio.platform.harness.task.SubagentTaskRunner;
import fun.fengwk.kkstudio.platform.harness.task.SubagentTurnAdmission;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 验证 {@link BuiltinToolCatalogConfiguration#subagentConfigProvider} 把 {@code
 * SystemSettings.AiRuntime} 的 subagent 字段完整映射为 {@link SubagentConfig}，以及 Contributor 装配。
 */
class BuiltinToolCatalogConfigurationTest {

  @Test
  void subagentConfigMapsAllAiRuntimeFields() {
    // 使用互不相同的非默认值，确保 per-parent 与 total 上限不会在装配时丢失或互换。
    SystemSettings.AiRuntime aiRuntime =
        new SystemSettings.AiRuntime(
            SystemSettingsTestFixture.AI_RUNTIME.retryMaxRetries(),
            SystemSettingsTestFixture.AI_RUNTIME.retryBackoffStrategy(),
            SystemSettingsTestFixture.AI_RUNTIME.retryBaseDelayMillis(),
            SystemSettingsTestFixture.AI_RUNTIME.retryMaxDelayMillis(),
            SystemSettingsTestFixture.AI_RUNTIME.compactionKeepRecentTokens(),
            4,
            7,
            13,
            89,
            SystemSettingsTestFixture.AI_RUNTIME.modelHttpRetryStatusCodes());

    SubagentConfig config =
        new BuiltinToolCatalogConfiguration()
            .subagentConfigProvider(new SystemSettingsSnapshot(customSettings(aiRuntime)))
            .subagentConfig();

    assertEquals(4, config.maxDepth());
    assertEquals(7, config.maxConcurrency());
    assertEquals(13, config.maxTotalConcurrency());
    assertEquals(89, config.maxTurns());
  }

  @Test
  void executionAdmissionPropertiesRejectNonPositiveValues() {
    HarnessExecutionAdmissionProperties properties = new HarnessExecutionAdmissionProperties();
    assertEquals(16, properties.getModel());
    assertEquals(64, properties.getTool());
    properties.setModel(3);
    properties.setTool(4);
    assertEquals(3, properties.getModel());
    assertEquals(4, properties.getTool());
    assertThrows(IllegalArgumentException.class, () -> properties.setModel(0));
    assertThrows(IllegalArgumentException.class, () -> properties.setTool(-1));
  }

  @Test
  void harnessCatalogBeanRegistersTaskAndFileTools() {
    TaskTool task = mock(TaskTool.class);
    when(task.descriptor()).thenReturn(descriptor("task"));
    when(task.requirements()).thenReturn(ToolRequirements.none());

    HarnessCatalog catalog =
        new BuiltinToolCatalogConfiguration()
            .harnessCatalog(mock(ResourceReadGateway.class), task, mock(ObjectProvider.class));
    assertEquals(
        ToolVisibility.SELECTABLE,
        catalog.findTool(BuiltinTools.TASK).orElseThrow().definition().visibility());
    assertEquals(
        ToolVisibility.INTERNAL,
        catalog.findTool("job_list").orElseThrow().definition().visibility());
    assertEquals(
        ToolVisibility.SELECTABLE,
        catalog.findTool(FileTool.READ_NAME).orElseThrow().definition().visibility());
  }

  @Test
  void subagentRunnerBeanWiresTurnAdmission() {
    ObjectProvider<HarnessRuntime> runtimeProvider = mock(ObjectProvider.class);
    AgentTaskService agentTasks = mock(AgentTaskService.class);
    SubagentTurnAdmission admission = mock(SubagentTurnAdmission.class);
    SubagentConfigProvider configProvider = () -> new SubagentConfig(3, 4, 0, 10);

    SubagentRunner runner =
        new BuiltinToolCatalogConfiguration()
            .subagentRunner(runtimeProvider, agentTasks, admission, configProvider);

    assertInstanceOf(SubagentTaskRunner.class, runner);
  }

  @Test
  void harnessCatalogContainsExactlyTheFiveFileTools() {
    TaskTool task = mock(TaskTool.class);
    when(task.descriptor()).thenReturn(descriptor("task"));
    HarnessCatalog catalog =
        new BuiltinToolCatalogConfiguration()
            .harnessCatalog(mock(ResourceReadGateway.class), task, mock(ObjectProvider.class));
    List<Tool> fileTools =
        catalog.tools().stream()
            .map(ToolContribution::tool)
            .filter(FileTool.class::isInstance)
            .toList();
    assertEquals(5, fileTools.size());
    assertEquals(
        Set.of("read", "write", "edit", "grep", "find"),
        fileTools.stream().map(tool -> tool.descriptor().name()).collect(Collectors.toSet()));
  }

  private static ToolDescriptor descriptor(String name) {
    return new ToolDescriptor(
        name,
        name + " description",
        name,
        new InputSchema("arguments", Map.of(), Set.of(), false),
        ToolSideEffect.READ_ONLY,
        Duration.ZERO);
  }

  private static SystemSettings customSettings(SystemSettings.AiRuntime aiRuntime) {
    return new SystemSettings(
        SystemSettingsTestFixture.TOOL,
        aiRuntime,
        SystemSettingsTestFixture.ENVIRONMENT,
        SystemSettingsTestFixture.BACKEND_NETWORK,
        SystemSettingsTestFixture.STORAGE_MEDIA,
        SystemSettingsTestFixture.MUX,
        SystemSettingsTestFixture.ADVANCED);
  }
}
