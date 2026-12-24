/**
 * App 节点之间的内部基础设施：节点注册与租约、内部 HMAC 认证及节点 owner 路由值类型。
 *
 * <p>职责边界：
 *
 * <ul>
 *   <li>{@link fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry} 只依据 {@code cluster_node}
 *       注册表返回当前未过期租约的节点内部 origin；{@link fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute}
 *       是节点路由的值类型。Environment owner 路由由 L2 环境域的 {@link
 *       fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes} 依据环境连接快照与节点租约解析。
 *   <li>{@link fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication} 为内部 HTTP/WS 请求提供
 *       HMAC 头签名与校验（绑定 method、canonical requestPath、目标实例 UUID、timestamp、nonce 与 30s 重放窗口）。
 *   <li>{@link fun.fengwk.kkstudio.platform.cluster.ClusterInternalRequests} 是内部端点共用的请求取值约定（认证头
 *       恰好一次、canonical path 逐字取原始 URI）。
 *   <li>{@link fun.fengwk.kkstudio.platform.cluster.NodeRpc} 在认证的节点 Mux 上调度有界、具名的请求响应； 业务 handler
 *       负责 owner 检查，调用方负责映射业务错误。
 * </ul>
 */
package fun.fengwk.kkstudio.platform.cluster;
