# L2 插件宿主

团队成员分别配置插件和凭据。即使两位成员在同一会话中调用同一个工具，Server 也按本次发起人选择配置和凭据。插件宿主负责隔离这些数据、创建插件实例并刷新凭据。

排查「已经保存，为什么还不能用」时，分三步看：数据库是否接受了配置、本节点能否租用相应版本的实例、本次请求还能否取得有效凭据。保存成功只保证第一步。

## 个人配置与凭据重置

用户通过 `/api/me/plugins` 管理自己的插件，系统管理员也只能管理本人的配置。带响应体的成功响应使用 `Cache-Control: no-store`，秘密字段只返回 `{description, configured}`。普通配置按 `(owner_user_id, plugin_id)` 存于 `plugin_configuration.config`，凭据另存于 `plugin_credential.payload`。

两列使用 PostgreSQL `json` 保留写入文本。普通配置按 Schema 归一化后的文本计量，凭据按插件提交的载荷文本计量。两者各自的 UTF-8 上限都是 **64 KiB**，包括分隔符与空白。顶层必须是对象，各层对象内都不允许重复键。

例如把 OpenCLI 指向另一台 Hub，宿主既要防止旧密钥发往新地址，也要防止保存时覆盖另一次授权。单独保存配置分三步：

1. 在事务外检查普通配置，解析插件声明的出站目标并检查策略，不连接目标。若决定凭据适用范围的字段（`credentialContextFields`）改变且已有凭据，须显式确认重置。确认后只使用本次新填的秘密值。
2. 用候选配置和候选凭据试建实例，随即关闭。`configure(...)` 不得执行网络 I/O。试建失败不写入配置。
3. 在事务中先锁个人配置行，再锁已有凭据行。复核配置版本与内容、凭据代次与版本，有变化则拒绝保存。配置版本更新、凭据处理和 `plugin_changed` 通知登记一起提交。

### 一次登录只能认领一次

交互授权把一次登录绑定到用户、插件、可选区域和当前配置版本。手动深链由用户提交；支持 OAuth 自动回调的插件由 Server 按回调目标与 `state` 识别尝试，不依赖浏览器会话。数据库不保存回调地址；尝试句柄和 `state` 只保存摘要，PKCE verifier 仅供 Server 使用，认领时从尝试记录清除。

回调通过本地校验后才原子认领，再在事务外获取凭据。凭据可用时，宿主在写回事务中复核配置版本与认领；成功回执、凭据替换与版本更新一起提交。重新登录、改配置或断开后，迟到的回调不能恢复旧授权。浏览器返回页不代表成功，回个人插件设置查看结果；失败或结果不明时发起新授权，不重放回调。静态密钥不参与此流程。

## 实例缓存与配置变更

[实例目录](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/catalog/PluginCatalogRuntime.java)按用户和插件缓存实例。租用是指调用方在使用期间持有实例，完成后释放。保存与租用并发时，如何避免新调用拿到旧实例？

```mermaid
---
title: 实例选择
---
flowchart TD
  A["工具调用或连接检查"] --> B["确定发起人和插件"]
  B --> C{"本节点有配置匹配的实例？"}
  C -->|有| D[租用实例]
  C -->|没有| E[锁外创建实例]
  E --> F{复核配置仍匹配？}
  F -->|否| G[丢弃候选并拒绝]
  F -->|是| H[在缓存中选择或安装实例]
  H -->|成功| D
```

每次租用先读当前配置，匹配才复用。配置变更后，旧实例不接受新租用，已有租用释放后才关闭。创建过程中配置再次变化时返回 `PLUGIN_NOT_APPLIED`。[每节点缓存](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/runtime/PluginCatalogConfiguration.java)上限为 **128** 项，每分钟扫描一次，空闲 **5 分钟**后可回收；达到上限且没有空闲实例可替换时返回 `PLUGIN_CACHE_BUSY`。

插件能为内置 Agent 提供直接工具（Direct Tool），也能通过模型上下文协议（MCP）提供个人服务。发现能力时逐个租用当前用户的插件；查询指定个人 MCP 服务、调用该服务或检查连接时租用目标插件。个人 MCP 通过 `kk-cli mcp` 访问，Direct Tool 经内置 Agent 的工具调用链执行；两者发现和使用时都要复核配置和凭据，不借用 Agent 所有者的凭据。连接检查是独立管理能力，可报告缺少凭据。

宿主不持有数据库行锁等待租用，也不在节点目录锁内构建实例。管理页逐个插件读取，单个实例不可用时仍能看到其已保存配置，但不能把保存成功当作本节点已应用。

### 导入配置不迁移授权

个人配置导出只包含插件 ID 和普通配置，不包含安装物、凭据或授权尝试。导入只接受本节点已安装插件的普通配置：未安装项列为跳过，同名配置保留。批量导入在事务外检查出站目标，再在事务内复核配置并整批提交。导入后按提示重新录入密钥或登录。

普通配置指纹在递归排序对象键后计算，保留数组顺序，不依赖 JSONB 输出的空格与键序。出站策略收紧不影响实例创建或复用；真正发送请求时仍要重新解析和检查目标，固定到本次获准的地址，不自动跟随重定向。

## 凭据刷新与重试条件

实例还在使用，不代表旧凭据仍可用。保存配置时，即使保留密钥也会切换已有凭据的代次（`generation`），使旧句柄失效。常规后台刷新只更新凭据版本，保持代次和普通配置版本不变。

每次取凭据都要匹配实例的配置版本、凭据代次和适用范围。远端拒绝认证时，宿主只作废与本次快照代次和版本一致的凭据。配置页显示 `CONNECTED` 不保证此刻可用：刷新进行中会拒绝读取（`AUTH_REFRESHING`），凭据到期后也不能使用（`EXPIRED`）。

只有声明刷新器的交互授权插件参与[后台续期](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/credential/PluginCredentialRefreshService.java)。租约是节点在有限时间内处理一次续期的权利，与调用方租用实例无关。

1. 每轮先回收过期租约，再按数据库时钟认领一条到期应刷新的 `CONNECTED` 或 `REFRESH_FAILED` 凭据，跳过已锁行；一次扫描最多 16 轮。默认租期 2 分钟。
2. 发送前按数据库时钟确认租约仍有效，在事务外调用远端。
3. [写回成功或失败](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/persistence/PluginCredentialRepository.java)时先锁定仍启用的所有者及匹配租约令牌、代次和版本的凭据行，再按数据库当前时间检查截止点。等待锁期间租约已过期，也不能写回。回收过期租约会清除令牌并推进版本，迟到结果不能覆盖新凭据。

| 结果 | 处理 |
| --- | --- |
| 返回可用的同区域凭据 | 替换凭据并恢复 `CONNECTED`，按新的刷新时间调度 |
| 能证明请求未发出（包括连接未建立），或刷新器正常返回但材料为空或不可用 | `REFRESH_FAILED`，按刷新扫描间隔延迟重试（默认 1 小时）；未过期的旧凭据仍可用 |
| 远端明确拒绝凭据 | `REAUTH_REQUIRED`，需要重新授权 |
| 可能已发出但无法确认结果，或扫描器回收过期刷新租约 | `REFRESH_UNCERTAIN`，停用旧凭据，不自动重试 |

如果保存配置时保留了正在刷新的凭据，也按结果未知处理，避免重复续期。注意区分**正常返回不可用材料**和**抛出异常**：例如 Mavis 收到过期的新令牌时抛出协议错误，刷新器没有正常返回，宿主按结果未知处理。

## 构建期插件接入

[插件宿主](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost)从启动时注册的插件定义中查找插件，租用发起人的实例列出和调用工具。插件通过宿主暂存产物，由平台在交付结果时将所引用的产物交给会话持有。

1. 在 [插件聚合模块](../../../server/plugins/pom.xml)下新建子模块，在 [Server 父模块](../../../server/pom.xml)统一管理版本。使用 `platform-plugin-api`、`common`。
2. 用 Plugin SDK 实现插件定义与实例，声明配置 Schema 和认证方式。通过实例能力声明 Direct Tool、一个个人 MCP 服务或连接检查，按需提供交互授权处理器与凭据刷新器，用单个自动配置类提供 `Plugin` Bean，在模块的 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` 中列出该类。
3. 在 [Web 构建配置](../../../server/web/pom.xml)中以 `runtime` 范围引入该模块，补齐脱敏、出站安全与资源限额测试。

启动时[宿主配置](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/configuration/PluginConfiguration.java)收集定义并建立注册表。接入后先核对个人插件列表是否出现对应 ID，再按能力验证连接检查或工具发现。[宿主测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/pluginhost)中，`PluginConfigurationServiceTest` 覆盖并发保存，`PluginCatalogRuntimeTest` 覆盖实例租用，`PluginCredentialRefreshServiceTest` 覆盖租约丢失与失败分类。

## 参考文档

- [Platform Plugin API](../platform-plugin-api.md)：插件身份注册、认证方式和访问宿主资源的接口
- [Platform 数据模型](data-model.md)：配置、凭据和授权尝试的表结构与索引

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
