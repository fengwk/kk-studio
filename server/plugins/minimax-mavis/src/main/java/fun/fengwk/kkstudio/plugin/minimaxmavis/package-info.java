/**
 * MiniMax Mavis 插件实现：Mavis 网关协议客户端、deep-link 认证、凭据刷新与载荷编解码、Plugin 安装定义与模型工具执行，以及注册这些 bean 的 Spring
 * auto-configuration。
 *
 * <p>协议侧固定 CN/EN 官方 origin 与 JWT 本地时限，解析失败与诊断信息统一去敏。本包依赖 Platform Plugin SPI（plugin-api）与 Spring
 * auto-configuration，不直接访问数据库；凭据加密落库、工具权限与对象存储由 Platform 服务承担，因此协议与工具逻辑可在无容器单元测试中直接驱动。
 */
package fun.fengwk.kkstudio.plugin.minimaxmavis;
