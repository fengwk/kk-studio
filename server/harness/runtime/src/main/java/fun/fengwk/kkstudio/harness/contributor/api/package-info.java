/**
 * 工具执行 SPI、执行上下文与进程内不可变工具目录。
 *
 * <p>本包提供 {@link fun.fengwk.kkstudio.harness.contributor.api.Tool} 及其执行请求、结果与历史动作渲染契约，以及按工具名唯一索引的
 * {@link fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog}。
 *
 * <p>仅依赖工具与 Environment 的值模型契约，不暴露 Runtime Store、gateway、transaction、lock、调度状态机、Spring 或 JDBC。
 */
package fun.fengwk.kkstudio.harness.contributor.api;
