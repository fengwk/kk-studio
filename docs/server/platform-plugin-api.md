# Platform Plugin API

构建期插件需要接入平台的配置界面、隔离凭据存储、对象存储与后台 Prompt 任务，但又不能反向耦合庞大的平台运行时或业务表。[`platform-plugin-api`](../../server/platform/plugin-api/pom.xml) 定义了插件与宿主之间的全部纯 SPI 契约，仅依赖 [Common](common.md) 与 Jackson 3，完全独立于 Harness、Canvas 与其他应用模块。

```mermaid
---
title: 插件 SPI 与受控端口
---
flowchart TD
  Jar["构建期插件 JAR"] --> Reg["启动期静态注册表"]
  Reg --> Inst["按用户配置生成的插件实例"]
  Inst --> Contrib["对外交付能力<br>PluginTool · CanvasFunction<br>连接检查"]
  Inst -. "受控上下文（PluginContext）" .-> Ports["宿主受控端口<br>凭据访问 · 资源网关<br>Prompt 任务"]
```

## 插件注册、配置与能力交付

SPI 定义位于 [`server/platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin`](../../server/platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin)：

| 契约 | 解决什么问题 | 核心约束 |
| --- | --- | --- |
| **插件定义与静态注册** | 声明插件身份与能力，启动期冻结 | 每个插件声明唯一 `pluginId`、展示名、版本、配置 Schema 与认证方式；可通过 `agentIdFields` 声明引用了个人 Agent 的配置项以接入目录校验和配置同步；启动期按 `pluginId` 升序冻结 classpath 全部插件（重名直接启动失败，无热插拔） |
| **配置 Schema 与代次** | 严格隔离普通配置与敏感凭据 | 复用 Common 的 `InputSchema`，JSON 上限 **64 KiB** UTF-8，拒绝未知字段与重复键；人工更新配置、授权或断开会推进用户级配置 `version`（写凭据时换代 `generation`），常规后台凭据刷新仅递增凭据自身版本并保持原代次与配置版本不变 |
| **认证模式（三选一）** | 覆盖无鉴权、静态密钥与外部授权 | 封闭三态：`None`（无凭据）、`StaticKey`（绑定 Schema 秘密字段）与 `DeepLink`（配合授权回调与可选的后台租约刷新器） |
| **独立插件工具（`PluginTool`）** | 让插件提供 Agent 可调用的同步工具 | 不进入 Harness 内置工具目录，由平台按 `pluginId` 列出与执行；入参含 `(operationId, argumentsJson, sessionId)`，返回 `(contents, error, detailsJson)` |
| **按类型交付贡献** | 让平台不感知具体产品类型 | `PluginInstance.contributions(Class<T>)` 返回配置期冻结的扩展列表（如 `PluginTool`、Canvas Function 适配器），宿主无需导入或理解产品域类型 |

## 只读连接检查（`PluginConnectionCheck`）

插件实例可按需声明只读连通性检查（由 `POST /api/me/plugins/{pluginId}/check-connection` 携带 `expectedVersion` 触发，响应强制 `no-store`）：

- **安全边界**：只发一次有界只读请求，不改配置、不自动重试；若远端返回 401/403，立即作废本次使用的凭据快照。
- **三项可证明结果**：只报告结构化状态，绝不回传异常堆栈、远端正文或明文凭据：

| 检查项 | 合法取值 | 判定边界 |
| --- | --- | --- |
| `Reachability` | `REACHABLE` / `UNREACHABLE` / `NOT_CHECKED` / `INDETERMINATE` | 未启用或未发出探测时为 `NOT_CHECKED` |
| `Authentication` | `ACCEPTED` / `REJECTED` / `UNAVAILABLE` / `NOT_CHECKED` | 仅远端明确拒凭据时为 `REJECTED`，本地缺有效凭据时为 `UNAVAILABLE` |
| `BrowserSession` | `UNKNOWN` | 本接口不核验浏览器登录态 |

## 宿主受控端口（`PluginContext`）

插件实例运行期间不直接连库或访问对象存储，只能通过绑定了「当前插件 + 当前用户 + 当前配置代次」的 `PluginContext` 调用三类受控端口；`support` 工具包另提供标准出站 HTTP 辅助（拦截私网 IP、DNS Pinning、禁用重定向、总截止响应流与日志脱敏）：

- **凭据访问端口**：按当前作用域读取隔离存储的凭据快照或作废已用快照（凭据与普通配置分表隔离、不提供应用层加密保证，接口绝不回显），秘密材料默认隐藏 `toString` 输出。刷新与调用异常明确区分「认证被拒」「未发出续期」与「凭据不可用原因」。
- **资源网关端口**：插件读写对象存储的唯一窄口——解析会话资源时校验会话持有并签发短期 HTTPS 下载地址；拉取远端媒体时按媒体类型有界流式暂存，强制执行出站策略且不跟随重定向。
- **Prompt 任务与媒体暂存端口**：允许受信任插件（如画布工作流）基于已接受的操作，以发起人身份提交无 Environment 的 `PLUGIN_TASK` Builtin 回合（支持确定性等待与停止），并将输入字节暂存为受校验上传句柄，不向插件暴露 Harness 内部消息或存储表结构。

## 参考文档

- [Common](common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Server](README.md) · [系统设计](../system-design.md)
