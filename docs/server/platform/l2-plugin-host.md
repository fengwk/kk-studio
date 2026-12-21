# L2 插件宿主

团队成员可以使用同一种插件。需要认证的插件由每个人单独授权。例如，两位成员在同一张画布上运行函数，Server 按**本次发起人**选择配置和凭据，不借用画布创建者的密钥。插件宿主负责隔离这些数据、创建插件实例并刷新凭据。

```mermaid
---
title: 插件宿主
---
block-beta
  columns 1
  block:entry["调用入口"]
    columns 3
    API["/api/me/plugins"]:::info
    ToolExec["PluginTool 调用"]:::info
    CanvasExec["画布函数调用"]:::info
  end
  block:core["PluginHost"]
    columns 2
    CfgSvc["配置与凭据服务"]
    Cache["用户实例缓存"]
  end
  block:back["存储与后台服务"]
    columns 3
    DB["配置、凭据与授权记录"]:::ok
    Refresh["凭据刷新"]:::ok
    Tools["工具目录适配"]:::ok
  end
  entry --> core
  core --> back
```

## 个人配置与凭据重置

用户通过 `/api/me/plugins` 管理自己的插件，系统管理员也只能管理本人的配置。响应使用 `Cache-Control: no-store`，秘密字段只返回 `{description, configured}`。普通配置存于 `plugin_configuration.config jsonb`，凭据存于 `plugin_credential.payload jsonb`，两者均要求顶层对象且 `::text` 的字节数不超过 **64 KiB**。普通配置按 `(owner_user_id, plugin_id)` 存储，凭据另表保存。

保存时检查配置版本、依赖的 Agent 和候选配置能否构造实例。`configure(...)` 校验配置并构造实例，不得执行网络 I/O。插件通过 `outboundDestinations(PluginConfig)` 声明启用配置的请求目标；宿主在保存或导入前、事务外取得目标并解析、检查出站策略，不连接目标。若修改了决定凭据适用范围的字段（`credentialContextFields`，如远端地址），而且已有凭据，必须显式确认 `confirmCredentialReset: true`，防止把旧密钥发给新服务器。普通配置指纹在递归排序对象键后计算，保留数组顺序，不依赖 JSONB 输出的空格与键序。成功时更新配置版本并登记 `plugin_changed` 通知；检查失败则不提交配置。

使用 Deep Link 认证时，先准备授权请求。处理回调时原子认领授权尝试并核对摘要，在事务外向远端核验，写回前再核对配置版本。

## 实例缓存与配置变更

```mermaid
---
title: 实例选择
---
flowchart TD
  A["工具调用或画布运行"] --> B["确定发起人和插件"]
  B --> C{"本节点有配置匹配的实例？"}
  C -->|"有"| D["租用实例"]:::ok
  C -->|"没有"| E["按个人配置创建，复核版本"]
  E -->|"成功"| D
```

每个节点按用户和插件缓存实例。每次租用先读当前配置，匹配才复用。配置变更后，旧实例不再接受新租用，已有租用释放后才关闭。创建过程中配置再次变化时返回 `PLUGIN_NOT_APPLIED`。缓存默认上限 **128** 个实例，空闲 **5 分钟**后可回收；达到上限且没有空闲实例可替换时返回 `PLUGIN_CACHE_BUSY`。

插件实例在节点级目录锁之外构建。按用户取得目录租用时不持有数据库行锁；Canvas 启动先取得租用，再锁定画布行。单独保存插件配置时，先在事务外校验候选配置，再在事务内复核配置版本以及凭据的代次和版本，有变化则返回版本冲突。配置导入要整批原子提交；宿主在开启导入事务前，对本批启用插件配置声明的目标解析并检查出站策略，不连接目标，再在事务内复核配置并提交。每次实际出站请求仍须重新解析和检查目标，并把连接固定到本次获准的地址；不自动跟随重定向，返回重定向响应前也会检查目标。策略收紧不会阻止既有插件实例构建或复用，出站请求在发送时因不符合当前策略而被拒绝。

实例还在使用，不代表旧凭据仍可用。保存配置时，即使保留密钥也会切换已有凭据的代次（`generation`），使旧句柄失效。常规后台刷新只更新凭据版本，保持代次和普通配置版本不变。

## 凭据刷新与重试条件

刷新器按数据库时钟认领到期凭据，在事务外调用远端。写回时核对凭据代次、版本和租约，迟到结果不能覆盖用户刚换的凭据。

| 结果 | 处理 |
| --- | --- |
| 能证明请求未发出 | `REFRESH_FAILED`，延迟后重试 |
| 远端明确拒绝凭据 | `REAUTH_REQUIRED`，需要重新授权 |
| 可能已发出但无法确认结果，或刷新租约过期 | `REFRESH_UNCERTAIN`，停用旧凭据，不自动重试 |

如果保存配置时保留了正在刷新的凭据，也按结果未知处理，避免重复续期。

## 构建期插件接入

[插件宿主](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost)实现个人目录的工具查询接口，保持 `pluginhost → catalog` 单向依赖。插件经存储服务把暂存产物加入历史。抓取远端媒体时检查目标地址、固定解析出的获准 IP，禁止自动重定向。

1. 在 [插件聚合模块](../../../server/plugins/pom.xml)下新建子模块，在 [Server 父模块](../../../server/pom.xml)统一管理版本。使用 `platform-plugin-api`、`common`，画布插件再引入 `canvas-spi`。
2. 实现插件定义与实例，通过 `contributions(...)` 按类型提供 `PluginTool` 或 Canvas Function 适配器，经单个自动配置类注册。
3. 在 [Web 构建配置](../../../server/web/pom.xml)中以 `runtime` 范围引入该模块，补齐脱敏、出站安全与资源限额测试。

## 参考文档

- [Platform Plugin API](../platform-plugin-api.md)：插件身份注册、认证方式和访问宿主资源的接口
- [Platform 数据模型](data-model.md)：配置、凭据和授权尝试的表结构与索引

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
