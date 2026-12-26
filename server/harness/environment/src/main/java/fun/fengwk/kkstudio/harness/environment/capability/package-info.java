/**
 * 跨 Environment 共享的原子 Capability 契约与目录。
 *
 * <p>本包定义原子 Capability 的执行描述符（id、{@code inputSchema}、{@code defaultTimeout}）、流式结果与请求/监听上下文，独立于模型
 * Tool 命名与权限展示。{@link
 * fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog} 按稳定 canonical
 * 顺序提供当前全部原子能力描述符；workdir 约束声明在各能力的 {@code inputSchema} 中，目录只存在于 arguments 中，需要 workdir
 * 的能力由传输层在发送前按目标操作系统校验绝对路径。
 *
 * <p>{@link fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport}
 * 定义调用侧传输窄端口：发送前异常区分 busy/unavailable（肯定未执行）与 uncertain（可能已接受且禁止重放）；事件流遵循 {@code PARTIAL* ->
 * exactly one terminal}，远端退出另由独立的 {@code onExitConfirmed} 正向证据确认，不能由结果终态推断。
 */
package fun.fengwk.kkstudio.harness.environment.capability;
