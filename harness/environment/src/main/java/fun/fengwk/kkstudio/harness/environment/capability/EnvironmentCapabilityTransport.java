package fun.fengwk.kkstudio.harness.environment.capability;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.util.UUID;

/**
 * Environment Capability 的调用侧传输窄端口。
 *
 * <p>实现只负责向冻结的 {@link EnvironmentId} 发送 Capability Invocation 并透传异步事件，不拥有持久化 Invocation 状态机。
 *
 * <p>实现必须在发送前按目标 Daemon 冻结的操作系统校验需要 workdir 的能力参数 —— 目录只存在于具体 arguments 中，传输外壳不携带第二份 workdir。
 */
public interface EnvironmentCapabilityTransport {

  /**
   * 启动一次 Capability Invocation。
   *
   * <p><b>发送前异常确定性（Pre-send certainty）：</b>
   *
   * <ul>
   *   <li>抛出 {@link EnvironmentCapabilityBusyException} 或 {@link
   *       EnvironmentCapabilityUnavailableException} 时，调用肯定未执行（definitely not executed）；
   *   <li>抛出 {@link EnvironmentCapabilitySendUncertainException} 时，调用可能已被接受（may have been
   *       accepted），调用方严禁重放。
   * </ul>
   *
   * <p><b>事件流式契约（Streaming & Terminal-once contract）：</b> 成功启动并返回执行句柄后，事件流必须严格满足 {@code PARTIAL* ->
   * exactly one terminal} 顺序透传给 {@code listener}：
   *
   * <ul>
   *   <li>远程 {@code FAILED} 和 {@code CANCELLED} 分别透传为 {@link
   *       EnvironmentCapabilityExecutionListener#onError(Throwable)} 并携带 {@link
   *       EnvironmentCapabilityFailedException} 和 {@link EnvironmentCapabilityCancelledException}；
   *   <li>terminal 事件之后到达的任何迟到事件（late event）必须静默丢弃；
   *   <li>返回句柄的 cancel 请求必须透传为远程 cancel，partial 与 terminal 的事件顺序不得重排。
   * </ul>
   *
   * @param environmentId 冻结的 Environment 路由身份，不得为 null
   * @param request Capability execution request
   * @param listener 接收 partial 与唯一 terminal 事件的执行监听器
   * @return 可取消的 execution handle
   * @throws EnvironmentCapabilityBusyException 发送前容量冲突，调用肯定未执行
   * @throws EnvironmentCapabilityUnavailableException 发送前目标不可用，调用肯定未执行
   * @throws EnvironmentCapabilitySendUncertainException 发送结果不确定，调用可能已被接受且不得重放
   */
  EnvironmentCapabilityExecutionHandle invoke(
      EnvironmentId environmentId,
      EnvironmentCapabilityExecutionRequest request,
      EnvironmentCapabilityExecutionListener listener);

  /**
   * 重新挂接一个已由远端 Daemon 接受的 Capability Invocation。
   *
   * <p>Only sends RECOVER, never INVOKE. Admission requires the current route's applied selection
   * to include the original capability persisted before the first send.
   *
   * <p>事件契约与 {@link #invoke} 相同：透传 partial 与恰好一个终态，外加退出确认；远端 {@code RECOVER_NOT_FOUND} 映射为 {@link
   * EnvironmentCapabilitySendUncertainException} 终态异常。
   *
   * @param environmentId 冻结的 Environment 路由身份，不得为 null
   * @param invocationId 远端调用的唯一标识，不得为 null
   * @param capability 原调用的能力标识，不得为 null
   * @param listener 接收 partial 与终态事件的监听器，不得为 null
   * @return 可取消的 execution handle
   * @throws EnvironmentCapabilityUnavailableException 本节点不持有该 Environment 的 READY 租约
   * @throws IllegalArgumentException 同一 invocationId 已在本节点登记
   */
  EnvironmentCapabilityExecutionHandle attach(
      EnvironmentId environmentId,
      UUID invocationId,
      String capability,
      EnvironmentCapabilityExecutionListener listener);
}
