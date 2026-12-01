/**
 * App 节点之间的内部基础设施：节点注册与租约、内部 HMAC 认证及 owner 单跳路由。
 *
 * <p>职责边界：
 *
 * <ul>
 *   <li>{@link fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry} 依据 {@code
 *       environment_connection} 的 owner/lease 快照与 {@code cluster_node} 注册表定位 Environment owner；陈旧
 *       owner、无 READY/租约或缺失注册行都不会被路由。
 *   <li>{@link fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication} 为内部 HTTP/WS 请求提供
 *       HMAC 头签名与校验（绑定 method、canonical requestPath、目标实例 UUID、timestamp、nonce 与 30s 重放窗口）。
 *   <li>{@link fun.fengwk.kkstudio.platform.cluster.ClusterInternalRequests} 是内部端点共用的请求取值约定（认证头
 *       恰好一次、canonical path 逐字取原始 URI），{@link
 *       fun.fengwk.kkstudio.platform.cluster.ClusterInternalErrors} 读取内部 problem 响应的类别、原因和详情；
 *       错误响应由宿主 Web advice 统一构造。
 *   <li>{@link fun.fengwk.kkstudio.platform.cluster.ClusterHttpTransport} 承担短请求的签名、有界响应、截止时间
 *       和取消，不负责业务路由、错误映射或流式中继。
 * </ul>
 */
package fun.fengwk.kkstudio.platform.cluster;
