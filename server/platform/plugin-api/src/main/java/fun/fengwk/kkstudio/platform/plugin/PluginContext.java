package fun.fengwk.kkstudio.platform.plugin;

import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;

import java.util.Objects;

/**
 * @param credentialAccess 当前用户和插件的凭据访问
 * @param resourceGateway 会话资源解析和远端媒体暂存
 * @param promptTasks 提示词任务提交、等待和停止
 * @param promptResources 提示词媒体暂存和丢弃
 */
public record PluginContext(
    PluginCredentialAccess credentialAccess,
    PluginResourceGateway resourceGateway,
    PluginPromptTasks promptTasks,
    PluginPromptResources promptResources) {

  public PluginContext {
    Objects.requireNonNull(credentialAccess, "credentialAccess");
    Objects.requireNonNull(resourceGateway, "resourceGateway");
    Objects.requireNonNull(promptTasks, "promptTasks");
    Objects.requireNonNull(promptResources, "promptResources");
  }
}
