/**
 * 内置 {@code task} 委派工具适配、运行期预算参数与 Prompt/Schema 加载。
 *
 * <p>{@link fun.fengwk.kkstudio.harness.tool.builtin.subagent.TaskTool} 在 {@code
 * BuiltinToolCatalog} 中以 {@code ToolVisibility.SELECTABLE} 注册；它把模型委派参数解析为 {@code
 * SubagentTaskRequest}，委托 {@code SubagentRunner} 持久接受子 Session/Thread 与 Join 后立即返回，不等待子任务完成。
 *
 * <p>{@code SubagentConfigProvider} 在每次决策点现读并发、深度与轮次预算参数；{@code SubagentPrompts} 负责工具描述与参数 Schema
 * 加载。本包不实现子任务的多轮调度引擎。
 */
package fun.fengwk.kkstudio.harness.tool.builtin.subagent;
