# L2 插件宿主

插件宿主（源码位于 [`server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost`](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost)）负责把基于 [Platform Plugin API](../platform-plugin-api.md) 开发的构建期插件真正运行起来：按用户隔离保存配置与凭据、维护有界实例缓存、后台安全刷新令牌，并为插件提供受控的资源读写端口。

```mermaid
---
title: PluginHost 组件结构
---
block-beta
  columns 1

  block:entry["调用入口"]
    columns 3
    API["/api/me/plugins"]:::info
    ToolExec["PluginTool 调用"]:::info
    CanvasExec["CanvasFunction 调用"]:::info
  end

  block:core["PluginHost 核心"]
    columns 2
    CfgSvc["配置与凭据服务"]
    Cache["按用户有界实例缓存"]
  end

  block:back["持久化与支撑能力"]
    columns 3
    DB["配置 · 凭据 · 认证尝试表"]:::ok
    Refresh["后台租约凭据刷新"]:::ok
    Tools["运行时工具目录适配"]:::ok
  end

  entry --> core
  core --> back
```

## 配置隔离、实例缓存与凭据刷新

- **按用户配置与安全重置**：普通配置（严格 JSON ≤ **64 KiB**）按 `(owner_user_id, plugin_id)` 保存并以 `version` 做乐观锁。配置服务是普通配置与凭据的唯一写入口：写入前先用候选配置预检插件构造与依赖 Agent，通过后推进版本并发布 `plugin_changed` 通知。修改绑定了凭据作用域的字段（`credentialContextFields`，如更换远端地址）时，必须显式确认 `confirmCredentialReset: true`，防止把旧密钥发给新服务器。
- **有界实例缓存与租用**：插件实例按 `(ownerUserId, pluginId)` 按需创建并缓存在内存（默认上限 **128** 个、空闲 **5 分钟**回收）。配置或凭据更新时无缝替换新实例，已在途租用继续执行到自然释放；缓存满且无空闲可驱逐实例时明确返回 `PLUGIN_CACHE_BUSY`。
- **凭据代次与租约刷新**：凭据独立存表并带 `generation` 代次——写入或替换凭据切换代次，常规后台刷新保持原代次。刷新器基于数据库时钟和租约令牌短事务认领、在事务外执行单次续期：远端明确拒凭据置为 `REAUTH_REQUIRED`，已发出无响应或租约过期置为 `REFRESH_UNCERTAIN`（停止自动重试，提示用户重新授权）。
- **单向工具目录与资源物化**：在 L2 `pluginhost` 侧实现 L2 `catalog` 的工具目录源（保持 `pluginhost → catalog` 单向无环）；插件生成的暂存资源经存储适配器物化入历史，拉取远端媒体强制执行 DNS Pinning、拦截私网且禁用重定向。
- **个人管理接口（`/api/me/plugins`）**：严格限定当前登录用户（系统管理员也只管自己），响应强制 `Cache-Control: no-store`，秘密字段只回传 `{description, configured}`；Deep Link 授权按「准备 → 原子认领校验摘要 → 事务外回调核验 → 终态核对版本」四步完成。

## 新增一个构建期插件的步骤

1. 在 [`server/plugins/pom.xml`](../../../server/plugins/pom.xml) 下新建子模块并在根 [`server/pom.xml`](../../../server/pom.xml) 统一管理版本，只依赖 `platform-plugin-api`、`common`（及画布插件所需的 `canvas-spi`）。
2. 实现插件定义与实例（通过 `contributions(...)` 按类型提供 `PluginTool` 或 Canvas Function 适配器），经单个自动配置类注册。
3. 在 [`server/web/pom.xml`](../../../server/web/pom.xml) 中以 `runtime` 范围引入该模块，并补齐脱敏、出站安全与预算上限测试。

## 参考文档

- [Platform Plugin API](../platform-plugin-api.md)：构建期插件纯 SPI，包含身份注册、配置凭据隔离与受控端口
- [Platform 数据模型](data-model.md)：Platform 持久化表的分层归属、索引约束与完整字段结构

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
