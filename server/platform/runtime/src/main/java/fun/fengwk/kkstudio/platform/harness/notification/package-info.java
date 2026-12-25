/**
 * Harness 公开变更订阅的平台实现：Thread 快照、执行树与待处理交互。
 *
 * <p>写入口只在事务内投递有损失效提示；本包定义 channel 并提供 {@code NotificationInvalidationSource} 与 {@link
 * fun.fengwk.kkstudio.platform.harness.notification.HarnessNotificationBinding}，不创建连接或线程，也不复制持久化事实。
 */
package fun.fengwk.kkstudio.platform.harness.notification;
