/**
 * Harness 控制面的 HTTP 边界与应用编排：待处理交互、Thread/Turn/Tool 命令、会话只读查询与请求摘要。
 *
 * <p>Controller 只声明 HTTP 路由与类型化参数并直接返回 DTO，操作者身份只来自认证主体 {@code StudioPrincipal}，请求体不能指定
 * actor。同包的应用服务与请求映射器负责请求校验、UUID 解析与事务/权限编排，并把客户端非法参数转换为 {@code DomainException}；HTTP
 * 状态码与错误响应由全局异常处理映射。
 */
package fun.fengwk.kkstudio.platform.harness.http;
