/**
 * Tool 描述、参数 schema、调用/结果值模型、工具执行 SPI 与进程内不可变工具目录。
 *
 * <p>{@link fun.fengwk.kkstudio.harness.tool.ToolDescriptor#name()} 是 Agent
 * 配置、权限、历史与运行时查询的唯一模型可见身份， {@link fun.fengwk.kkstudio.harness.tool.ToolDescriptor} 表达 route-neutral
 * 的功能描述， {@link fun.fengwk.kkstudio.harness.tool.AgentToolDefinition} 组合描述与可见性， {@link
 * fun.fengwk.kkstudio.harness.api.tool.ToolArgumentCanonicalizer} 对调用参数执行归一化与校验，{@link
 * EnvironmentSupport} 表达工具与执行环境的关系， {@link fun.fengwk.kkstudio.harness.tool.ToolResult} 强制执行
 * detailsJson 1 MiB 与最多 64 个 contents 项边界。
 *
 * <p>{@link fun.fengwk.kkstudio.harness.tool.Tool} 是阻塞执行 SPI；{@link
 * fun.fengwk.kkstudio.harness.tool.HarnessCatalog} 是保留给定顺序、按模型可见工具名唯一索引的不可变目录。 本包只依赖工具与 Environment
 * 值模型契约，不导入 {@code harness.runtime.*}，不暴露 Runtime Store、transaction 或 lock；权限、调度和 durable
 * 状态由上层模块负责。
 */
package fun.fengwk.kkstudio.harness.tool;
