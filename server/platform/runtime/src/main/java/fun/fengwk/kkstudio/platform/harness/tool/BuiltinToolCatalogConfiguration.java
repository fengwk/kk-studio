package fun.fengwk.kkstudio.platform.harness.tool;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.builtin.BuiltinToolCatalog;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.SubagentConfig;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.SubagentConfigProvider;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.SubagentRunner;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.TaskTool;
import fun.fengwk.kkstudio.platform.harness.task.SubagentTaskRunner;
import fun.fengwk.kkstudio.platform.harness.task.SubagentTurnAdmission;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

/**
 * 装配 {@code task} 工具，并暴露进程内唯一的 {@link HarnessCatalog} bean。
 *
 * <p>核心内置装配为无条件装配（不使用 {@code @ConditionalOnBean}），确保缺失必要依赖时在启动期明确失败， 而不会静默降级并丢失最小功能集。
 *
 * <p>异步 task 的 {@link SubagentTaskRunner} 只负责校验并调用 Runtime 的原子接受；匹配与交付由 Runtime 负责。
 */
@Configuration(proxyBeanMethods = false)
public class BuiltinToolCatalogConfiguration {

  /**
   * task/subagent 的并发与预算现读通道：每次决策点从 {@link SystemSettingsSnapshot} 映射 {@code aiRuntime.subagent*}。
   */
  @Bean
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
  public SubagentRunner subagentRunner(
      ObjectProvider<HarnessRuntime> runtimeProvider,
      SubagentTurnAdmission admission,
      TurnPreparation turnPreparation,
      SubagentConfigProvider subagentConfigProvider,
      IdGenerator idGenerator) {
    // HarnessRuntime 依赖工具目录，task 工具在接受委派时解析 Runtime。
    return new SubagentTaskRunner(
        runtimeProvider::getObject,
        admission,
        turnPreparation,
        subagentConfigProvider,
        idGenerator);
  }

  @Bean
  public TaskTool taskTool(SubagentRunner subagentRunner, ObjectMapper objectMapper) {
    return new TaskTool(subagentRunner, objectMapper);
  }

  @Bean
  public HarnessCatalog harnessCatalog(
      ResourceReadGateway resourceReadGateway,
      TaskTool taskTool,
      ObjectProvider<HarnessRuntime> runtimeProvider) {
    return BuiltinToolCatalog.create(resourceReadGateway, taskTool, runtimeProvider::getObject);
  }
}
