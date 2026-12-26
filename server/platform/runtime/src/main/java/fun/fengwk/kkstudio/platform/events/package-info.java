/**
 * 各产品模块共享的进程内事件订阅原语。
 *
 * <p>{@link fun.fengwk.kkstudio.platform.notification.SubscriptionFanOut} 只提供 UUID
 * 定点/全局注册、幂等注销与消费者隔离投递，不携带领域事件语义、不做持久化，也不接管 LISTEN 连接。
 */
package fun.fengwk.kkstudio.platform.events;
