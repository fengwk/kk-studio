/**
 * 把 Runtime Model 端口绑定到 Provider 解析、并发准入与媒体物化的生产适配层。
 *
 * <p>{@link fun.fengwk.kkstudio.platform.harness.model.PlatformModelGateway} 在 {@code admit} 阶段经
 * {@code ProviderResolutionService} 解析冻结请求并尝试获取并发名额（不发送请求；容量耗尽返回携带现读延迟的 {@code Busy}），在 {@code run}
 * 的调用线程上同步执行 {@code ModelProvider.stream} 并把同线程回调收敛为增量 sink 与唯一终态；名额在 {@code run} 返回或 {@code close}
 * 时释放，本类不拥有线程池或回调桥。
 *
 * <p>{@link fun.fengwk.kkstudio.platform.harness.model.ModelExecutionConfiguration} 装配并发准入、Provider
 * 流式传输的巡检调度器、 Provider 工厂与模型发现；Busy 重试延迟每次判定从 {@code SystemSettingsSnapshot} 现读。图片与媒体物化由本包其余组件承担。
 */
package fun.fengwk.kkstudio.platform.harness.model;
