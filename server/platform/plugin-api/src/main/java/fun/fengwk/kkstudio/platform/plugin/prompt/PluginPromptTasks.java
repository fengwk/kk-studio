package fun.fengwk.kkstudio.platform.plugin.prompt;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * 宿主提供的一次性 Prompt 任务端口：以受信 system 文本与有序内容启动一次独立 Agent 调用，并观察其终态报告。
 *
 * <p>句柄是可持久化、可重启恢复的 {@link UUID}；宿主内部如何派生 join invocation 不暴露给插件。观察语义由宿主保证：非 COMPLETED 的终态只产生受控
 * outcome 错误，绝不回显远端 URI、凭据或 cause。
 */
public interface PluginPromptTasks {

  /**
   * 与接受事务原子提交一次新任务的源 Prompt，返回可持久化的任务句柄。
   *
   * <p>宿主通过已接受的 Canvas Function operation 确定 Actor，并在该 Actor 的目录中解析 {@code agentId}；插件不能声明 Actor
   * 身份。
   *
   * @param origin 已接受的 Canvas Function operation 引用
   * @param agentId 插件配置冻结的 Builtin Agent UUID
   * @param systemText 受信 system 文本；由宿主包裹为前导 reminder，空白表示不注入
   * @param contents 有序内容，顺序即最终 USER 消息顺序
   */
  UUID submit(
      PluginPromptTaskOrigin origin,
      UUID agentId,
      String systemText,
      List<PluginPromptContent> contents);

  /**
   * 等待任务终态并返回最终 Assistant 文本。
   *
   * <p>超时或 {@code continueWaiting} 不再成立时停止本任务后失败，绝不会把未落定的结果当成成功。
   */
  String await(
      PluginPromptTaskOrigin origin,
      UUID taskId,
      Duration timeout,
      BooleanSupplier continueWaiting);

  /** 停止任务：只作用于该来源操作接受的任务，并容忍任务已经不存在。 */
  void stop(PluginPromptTaskOrigin origin, UUID taskId);

  /** 停止该来源操作唯一派生的任务；供 Canvas 在终止事务内撤销关联任务。 */
  void stop(PluginPromptTaskOrigin origin);
}
