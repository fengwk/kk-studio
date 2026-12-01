/**
 * 浏览器应用事件连接上的 IDE 使用意图与已确认持有证明。
 *
 * <p>事件节点只在本机内存按物理连接身份（{@code eventNodeId,connectionId}）维护一个 browser session 的完整使用列表：每次 {@code
 * ide-use} 原子替换或幂等确认，断线立即撤销该连接的全部证明。没有 {@code bindingEpoch} 的条目只登记开窗意图，不构成续租证明。
 *
 * <p>Owner 通过 {@link fun.fengwk.kkstudio.ide.browser.IdeBrowserUseClient} 原子认领 pending
 * 意图或读取绑定证明，同节点直接访问登记表，跨节点 只经当前事件节点的租约并用内部 HMAC 认证。一次性许可固定 Daemon 实例，随该 pending 意图撤销；返回许可不执行开窗命令。
 */
package fun.fengwk.kkstudio.ide.browser;
