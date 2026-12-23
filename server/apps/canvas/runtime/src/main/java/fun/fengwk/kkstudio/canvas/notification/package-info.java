/**
 * Canvas revision 通知纵向切片：{@code canvas_revision} 通道定义、revision 事件源与生产方入口。
 *
 * <p>{@link fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasVersionNotifications} 独占通道常量 {@code
 * canvas_revision}，写侧 {@code PostgresqlCanvasChangeNotifier} 与宿主 LISTEN 注册都引用它，不保留第二处定义。版本推送的注册与分发复
 * 用 {@code platform.notification.VersionNotificationHub}；本包只读取 {@code canvas_document} 权威
 * revision、解析 payload 并映射 revision 事件，不持有 LISTEN 连接、不认识浏览器传输。宿主注册 LISTEN 后把通知与 resync 交给生产方入口，再把产生的
 * version/revision 信号转发给浏览器。初始 cursor 来自持久表，丢通知、畸形 payload 与重连都由 resync 收敛。
 */
package fun.fengwk.kkstudio.canvas.notification;
