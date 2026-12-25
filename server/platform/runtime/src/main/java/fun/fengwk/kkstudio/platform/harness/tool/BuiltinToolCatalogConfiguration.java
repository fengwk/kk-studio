package fun.fengwk.kkstudio.platform.harness.tool;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinToolCatalog;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.FileTool;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentConfig;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentConfigProvider;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.SubagentRunner;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.TaskTool;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.platform.agenttask.AgentTaskService;
import fun.fengwk.kkstudio.platform.harness.task.SubagentTaskRunner;
import fun.fengwk.kkstudio.platform.harness.task.SubagentTurnAdmission;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.util.List;

/**
 * 装配第一方内置工具（5 个逐调用路由的文件工具与 {@code task}）并暴露进程内唯一的 {@link HarnessCatalog} bean。
 *
 * <p>核心内置装配为无条件装配（不使用 {@code @ConditionalOnBean}），确保缺失必要依赖时在启动期明确失败， 而不会静默降级并丢失最小功能集。
 *
 * <p>异步 task 的 {@link SubagentTaskRunner} 只负责校验并调用 Runtime 的原子接受；匹配与交付由 Runtime 负责。
 */
@Configuration(proxyBeanMethods = false)
public class BuiltinToolCatalogConfiguration {

  private static List<Tool> fileTools(ResourceReadGateway resourceReadGateway) {
    return List.of(
        new FileTool(
            "read",
            FileTool.Operation.READ,
            "read.md",
            EnvironmentCapabilityIds.FS_READ,
            ToolSideEffect.READ_ONLY,
            resourceReadGateway),
        new FileTool(
            "write",
            FileTool.Operation.WRITE,
            "write.md",
            EnvironmentCapabilityIds.FS_WRITE,
            ToolSideEffect.IDEMPOTENT,
            resourceReadGateway),
        new FileTool(
            "edit",
            FileTool.Operation.EDIT,
            "edit.md",
            EnvironmentCapabilityIds.FS_EDIT,
            ToolSideEffect.NON_IDEMPOTENT,
            resourceReadGateway),
        new FileTool(
            "grep",
            FileTool.Operation.GREP,
            "grep.md",
            EnvironmentCapabilityIds.FS_GREP,
            ToolSideEffect.READ_ONLY,
            resourceReadGateway),
        new FileTool(
            "find",
            FileTool.Operation.FIND,
            "find.md",
            EnvironmentCapabilityIds.FS_FIND_FILES,
            ToolSideEffect.READ_ONLY,
            resourceReadGateway));
  }

  /**
   * task/subagent 的并发与预算现读通道：每次决策点从 {@link SystemSettingsSnapshot} 映射 {@code aiRuntime.subagent*}。
   */
  @Bean
  @ConditionalOnMissingBean
  public SubagentConfigProvider subagentConfigProvider(
      SystemSettingsSnapshot systemSettingsSnapshot) {
    return () -> {
      SystemSettings.AiRuntime aiRuntime = systemSettingsSnapshot.get().aiRuntime();
      return new SubagentConfig(
          aiRuntime.subagentMaxDepth(),
          aiRuntime.subagentMaxConcurrency(),
          aiRuntime.subagentMaxTotalConcurrency(),
          aiRuntime.subagentMaxTurns());
    };
  }

  @Bean
  @ConditionalOnMissingBean
  public SubagentRunner subagentRunner(
      ObjectProvider<HarnessRuntime> runtimeProvider,
      AgentTaskService agentTaskService,
      SubagentTurnAdmission admission,
      SubagentConfigProvider subagentConfigProvider) {
    return new SubagentTaskRunner(
        runtimeProvider::getIfAvailable, agentTaskService, admission, subagentConfigProvider);
  }

  @Bean
  @ConditionalOnMissingBean
  public TaskTool taskTool(SubagentRunner subagentRunner, ObjectMapper objectMapper) {
    return new TaskTool(subagentRunner, objectMapper);
  }

  @Bean
  public HarnessCatalog harnessCatalog(
      ResourceReadGateway resourceReadGateway,
      TaskTool taskTool,
      ObjectProvider<HarnessRuntime> runtimeProvider) {
    List<Tool> files = fileTools(resourceReadGateway);
    return BuiltinToolCatalog.create(
        files.get(0),
        files.get(1),
        files.get(2),
        files.get(3),
        files.get(4),
        taskTool,
        runtimeProvider::getObject);
  }
}
