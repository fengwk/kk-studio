/**
 * Harness 对外公开的控制与查询契约。
 *
 * <p>提示型变更订阅由平台 {@code NotificationInvalidationSource} 提供，不在本包重复定义契约；权威事实始终来自查询。
 *
 * <p>命令、会话、历史、线程、工具、压缩与交互等公开值按职责放在本包及其子包；Thread 快照中的 generation 中立投影位于 {@code
 * api.generation}。存储、驱动和运行状态机不属于本包。
 */
package fun.fengwk.kkstudio.harness.api;
