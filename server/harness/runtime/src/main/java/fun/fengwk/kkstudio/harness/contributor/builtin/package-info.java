/**
 * 第一方内置功能包 Contributor 及内置工具定义。
 *
 * <p>本模块承载唯一的 {@link BuiltinHarnessContributor} 贡献者入口，集中注册系统内置的 13 个统一工具（5 个文件工具、1 个 {@code
 * shell}、3 个 LSP 工具、可选择的工具 {@code task}、人工输入工具 {@code ask_user}，以及内部工具 {@code job_list} 与 {@code
 * job_cancel}）。其中 {@code read} 声明 ROUTED 环境关系，{@code write}、{@code edit}、{@code grep}、{@code
 * find}、{@code shell} 与 3 个 LSP 工具声明 REQUIRED 环境关系，{@code ask_user}、{@code job_list} 与 {@code
 * job_cancel} 声明 NONE；{@code task} 可选择启用且声明 NONE.
 *
 * <p>依赖与边界：
 *
 * <ul>
 *   <li>依赖 {@code harness-common}、{@code harness-contributor-api}、{@code harness-tool}、{@code
 *       harness-environment} 与 Jackson；
 *   <li>不直接实现底层 Environment transport 或 Daemon 进程通信；
 *   <li>不管理 durable 事务与持久化调度；
 *   <li>{@code ask_user} 只提供模型可见契约，等待与答案物化由 Runtime 拥有。
 * </ul>
 *
 * <p>关键不变量：每个内置工具的模型可见 name（{@code read}/{@code write}/{@code edit}/{@code shell}/{@code
 * grep}/{@code find}/{@code lsp_*}/{@code task}/{@code ask_user}/{@code job_list}/{@code
 * job_cancel}）是全局唯一产品身份，并在系统启动时一次性装配冻结。
 */
package fun.fengwk.kkstudio.harness.contributor.builtin;
