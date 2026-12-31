# L2 个人能力目录

在[个人能力目录](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog)中，配置内置 Agent（Builtin）要先选单模型或模型组，Server 再通过单模型绑定的上游服务（Provider）调用模型。本地 Agent（Local）直接选择执行环境上的原生程序，不绑定目录里的默认模型。登录用户只管理自己的目录，管理员也不能借此读写他人的资产。

## 实体关系与所有权规则

配置一个 Agent 需要哪些已有资产？箭头指向被引用的配置。图中配置均属于同一用户。

```mermaid
---
title: 目录依赖
---
flowchart TD
  A["内置 Agent"] -->|默认模型| M["单模型或模型组"]
  M -->|直接或经成员| P["上游服务"]
  A -->|可选| D["子 Agent"]
  L["本地 Agent"] --> E["执行环境"]
  E -->|有序选择| S["技能包"]
  E -->|有序选择| C["MCP 服务"]
```

从空目录开始配置内置 Agent，先建 Provider，再建单模型，最后选择单模型或把多个成员编成组。模型组不保存自己的 Provider，每次调用使用所选成员绑定的服务。

同一用户的 Provider 和模型分别按归一化名称去重，单模型与模型组共用名称。Agent 名称在同一用户的同一环境内唯一，内置 Agent 的空环境单独成组。表间用 ID 关联，复合外键要求两端属于同一用户。

| 资产 | 更新和删除时如何定位 | 创建后能否改名 |
| --- | --- | --- |
| Provider | 名称 | 名称和协议类型均不可改 |
| 单模型、模型组 | 逻辑名称，可含 `/` | 可改，保留 ID 和已有引用；不能在单模型与组之间转换 |
| Agent | ID | 不可改 |

三类资产的更新和删除均校验 `expectedVersion`。多表互斥写入按 `Agent → Provider → 单模型（数字 ID 升序）→ 模型组 → 成员与冷却记录` 的顺序加锁，避免逆序等待。

## Provider、Model 与 Model Group

Provider 支持 `openai`、`openai_responses`、`anthropic`、`google`。创建、更新或导入时，`baseUrl` 可留空；非空时必须是包含主机的 HTTP 或 HTTPS 地址，不得包含用户信息、查询参数或片段。地址最多 512 字符。端口可省略，显式端口范围为 1–65535。如果更改地址会使已有模型的提示缓存档位失效，Server 拒绝更新。

- **调用策略**：创建或导入时，`modelCallTimeoutMillis`（总超时）和 `modelCallIdleTimeoutMillis`（空闲超时）可省略并使用产品默认值；更新时两项必填，均为正毫秒数。HTTP 重试状态码白名单为 `null` 时继承系统设置，空数组表示不按 HTTP 状态码重试。
- **凭据**：通过 `SecretUpdate` 的 `KEEP`、`SET`、`CLEAR` 保留、设置或清除。创建与更新均限制凭据最多 512 个 Unicode 码点。读取只返回 `configured` 布尔值。
- **单模型（`MODEL`）**：绑定本人的 Provider 和上游 `modelId`。上游标识独立于逻辑名称。模型配置保存推理、工具和模态能力、有序变体与默认变体、提示缓存档位及[多档价格规则](../harness/model.md#用量与计价)。
- **模型组（`GROUP`）**：不直接绑定 Provider，只能按顺序选择本人的单模型。允许同一模型的不同变体，禁止重复组合或嵌套组。能力摘要取成员交集，只读；成员必须有共同输入模态。

组策略包括触发切换的 `fallbackStatusCodes`（400–599）和 `cooldownSeconds`（0 表示仅本次切换，不写冷却）。只有有序的「成员模型、变体」列表改变时才重建成员行。冷却按组、成员和变体记录，只对同一组版本生效。组版本变化使旧冷却失效，删除成员行才级联删除对应冷却。

### 修改和删除前的引用检查

Provider 仍绑定模型、模型仍被 Agent 或模型组引用时，删除返回 `409 IN_USE`。修改单模型若删除仍被引用的变体，或使所属组失去共同输入模态，也返回 `409 IN_USE`，不保存修改。删除未被引用的组会级联清除成员关系与冷却，不删除成员模型。

## Agent 定义、委派与直接删除

- `builtin` 指定本人名下的 `defaultModelId`（单模型或模型组），可配置变体、系统提示词、工具和子 Agent。
- `local` 绑定本人的 `environmentId` 与主机上的 `runtime`，可配置模型、思考强度、`nativeAgent`（仅 `claude`）、`launchArgs`，没有目录默认模型或系统提示词。`pi`、`dsh`、`bottega` 不接受非空 `launchArgs`。绑定不授予环境使用权。环境软删除后保留绑定，所有者需重新绑定才能继续使用。即使 Agent 已软删除，外键仍阻止物理删除其绑定的环境。

**共享只给指定用户。** `/api/platform/agents/{id}/shares` 与 `/api/platform/environments/{id}/shares` 由所有者 `GET` 列出受领人、`PUT /{userId}` 共享、`DELETE /{userId}` 撤销。受领人用 `DELETE /me` 放弃共享，不退出空间。ID 必须为正，不能共享给自己；新增要求双方启用（否则 `ACCOUNT_UNAVAILABLE`），重复共享报 `409 ALREADY_SHARED`，删除不存在的关系报 `404`。所有者可撤回对已停用账号的共享；所有者停用也不妨碍受领人放弃共享。

**借用与配置分开。** 用 `GET /api/workbench/agents` 和 `GET /api/workbench/environments` 核对自有及借用资产。借用者不能修改或转授资产。借用内置 Agent 使用所有者的模型，不改变执行用户，也不附送环境资格。个人定时任务只能使用自有 Agent 和自有环境，包括已有分支绑定的环境。

**CLI 权限分别设置。** `cliPermissions` 是不重复的 `READ`、`COLLABORATE`、`ORGANIZE`、`MANAGE_AGENT`、`MANAGE_SCHEDULE`、`MANAGE_RESOURCE`、`SHARE`、`DELETE` 子集。创建 Agent 时省略该字段默认仅 `READ`，显式 `[]` 表示不授权，`null` 非法。HTTP 整体更新必须显式提交该字段，避免遗漏时重新授予 `READ`。Agent 所有者设置上限；受领人在工作台用 Agent 共享路径下的 `GET /me/cli-permissions` 查有效集合，`PUT` 提交 `{cliPermissions}`。没有当前共享或超出上限不能写入（`CLI_NOT_GRANTED`）。运行时取两者交集，不从写权限推导读权限。[直授集成测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/catalog/definition/DirectShareIntegrationTest.java)验证受领人放弃后重新获得共享时，受领人的选择重置为 `READ`，仍受当前上限限制。

**环境技能包与项目技能分开。** 环境所有者选择安装哪些包，Agent 不选包。执行期间有有效的 CLI 句柄和 `READ` 权限时可用 `kk-cli skill list` 查看技能。内置 Agent [写入提示词](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/task/AgentPromptComposer.java)的是宿主返回的项目技能，不是环境安装清单；本地 Agent 保留原生发现。

**委派按 ID 执行。** 父 Agent 只能选择同一所有者的子 Agent，不能引用自身，模型可见的子 Agent 名称必须唯一。保存时检查可确定的环境冲突，实际委派时再次检查本地子 Agent 的绑定与父执行环境是否一致，不一致返回 `LOCAL_ENVIRONMENT_MISMATCH`。模型从冻结的名称列表选择，执行目标由冻结的 Agent ID 确定。更新时只增删变化的关系，仅对移除的关系发布 `AgentDelegationRemoved`。

**列表与线程展示。** `environmentReady` 表示绑定环境有可用路由。环境软删除后列表保留绑定 ID，不再填入环境名称和就绪值。线程按 Agent ID 读取当前名称，按当前模型配置和模型 ID 解析展示名与上下文上限。所有者停用不会隐藏名称。线程的环境名称取自执行身份中的环境 ID，尚无执行身份时为空。

### 删除 Agent

[Agent 服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/definition/AgentService.java)处理删除请求（`DELETE /api/platform/agents/{id}?expectedVersion=`）：

1. 按所有者和 ID 锁定记录，记录不存在或已删除时返回 `404`。先检查版本，再检查入向委派；仍被其他活跃 Agent 引用为子代理时返回 `409 IN_USE`。通过后清除直接共享。
2. 在短事务内建立保存点，尝试物理删除。若外键阻止删除（例如定时任务或会话仍有引用），回滚到保存点，改写 `deleted_at`，清空 `default_model_id`，删除出向委派关系。
3. 活跃行的部分唯一索引释放名称。提交后 `AssetUnavailable(AGENT)` 的监听器暂停定时任务并停止失权运行。

验证引用是否保留时，用[模型改名测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/catalog/model/ModelRenameIntegrationTest.java)检查组成员仍能解析原 ID，用 [Agent 集成测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/catalog/definition/AgentServicePostgresIntegrationTest.java)区分入向引用阻止删除、软删除释放出向关系。

## 个人技能库

每位用户在同一 Git 仓库上只建一个技能包。预览后按 `SKILL.md` 中的名称选择技能，保存时固定同一提交，手动更新才读取新版本。环境按包 ID 引用，更新包无需重选。

删除包前先从所有环境解除绑定。删除不访问上游，版本检查与存储引用释放在同一事务内完成。

Server 只从公网 HTTPS 地址读取提交树，不检出工作区或执行仓库脚本。私有仓库令牌只交给 Server。技能脚本在宿主中运行，借用环境也能使用所选包，不能把包变量视为对执行用户保密。具体请求和限制见[技能库与同步规格](l3-harness-platform-spec.md#技能库与同步)。

## 运行时工具目录契约与 HTTP 入口

以下路径以 `/api/platform` 为前缀。`/providers`、`/models`、`/agents` 提供个人资产列表、新建、更新与删除，`/skill-packages` 管理个人技能库。配置模型时要区分三种查询：

- **上游实际列表**：`GET /providers/{name}/remote-models` 按出站安全策略请求该 Provider。参数错误按校验错误处理，远端请求失败按上游错误处理。
- **草稿能力和价格**：`GET /models/capabilities` 根据 `providerName` 对应的协议、地址与 `modelId` 在本地推导提示缓存选项，不要求已保存模型，也不探测上游。`POST /models/pricing-preview` 预览计价。
- **公共候选目录**：登录用户通过 `GET /model-catalog` 按 `query`、`cursor` 和 `limit`（默认 20，最多 50）分页查询 models.dev 的候选项，不会自动添加个人模型。输入能力同时识别类别名（如 `image`）和具体媒体类型（如 `image/png`），无法识别的值在候选项中提示。节点按需加载，内存缓存 6 小时，并发加载共用一次下载。只有管理员可 `POST /model-catalog/refresh`，接口发起或复用下载后返回当前页。加载失败保留上次成功快照，在页面的 `error` 字段报告错误。

其他配置冲突返回 `409`：`MODEL_CHANGED` 表示更新期间模型组已变化，应重新读取；`SKILL_REPOSITORY_ADDRESS_IMMUTABLE` 表示不能更换技能仓库地址；`AGENT_REFERENCE_UNAVAILABLE` 表示 Agent 引用的模型或子代理已不可用，应修改 Agent。

### 工具列表与执行授权

`GET /tools` 返回内置 Agent 可勾选的工具 `name` 与 `description`：固定的可选内置工具，以及当前用户可用的 Direct Tool。Direct Tool 名称以字母开头，只含 ASCII 字母、数字、`_`、`-`，最多 64 字符；与任一内置工具同名的插件贡献不采用，多个可用插件的同名贡献都不进入候选。个人 MCP 和环境 MCP 不在此清单中，通过 `kk-cli mcp` 发现和调用。

保存 Agent 时校验选择；调用前复核当前工具或子 Agent 权限、冻结定义和环境要求。Direct Tool 根据发起人而不是 Agent 所有者解析。回合冻结 Direct Tool 的插件来源、插件版本、配置版本和工具定义；执行前后的授权复核还检查插件凭据与冻结定义。共享 Agent 的发起人不能借用所有者的插件；工具不可用或定义变化时，检查本人的插件配置和授权，再发起新回合。调用已经开始后失权不会交付结果，也不能据此认定远端未执行。

## 目录导入与导出

`/api/me/config-sync` 只处理当前用户的配置，用于把选定目录迁移到另一账号或部署。`GET` 列出可选项，`POST /export` 把选择及所需依赖导出为 `kk-studio-user-config-v1` YAML。文件按业务名称引用目录（插件按 `pluginId`），不带数据库 ID、并发版本、运行状态或秘密值。选中模型组会纳入成员与 Provider；选中 Agent 会纳入其模型、环境和子 Agent 等依赖。环境按名称引用 MCP 服务和技能包；导入新包时重新获取仓库内容。

先用 `POST /check-import` 预检，再用 `POST /import` 提交。导入不覆盖同名资产：有冲突时须以 `keepExisting: true` 确认保留，并原样提交当前 `confirmedConflicts` 集合；集合已变时返回 `409 CONFIG_SYNC_CONFLICTS`，须重新预检。冲突识别按归一化业务名称（插件 ID 精确匹配）；手工编辑 YAML 时，Provider 和模型引用使用目标目录或同一文件中的确切名称拼写，不要依赖大小写或 Unicode 写法差异仍能解析依赖。

缺少依赖、Direct Tool 不可用或歧义、插件未安装等会列为 `skipped`；继续需显式设置 `allowPartial: true`。已声明字段的非法值不是可确认跳过的缺项。可导入项整批提交。按 `credentialsRequired` 提示检查 Provider 密钥、环境 MCP 秘密或插件凭据。若 Agent 依赖个人 Direct Tool，先确认目标部署已安装对应插件，并用目标账号配置和授权；工具可见后再重试被跳过的 Agent。

## 参考文档

- [Platform 数据模型](data-model.md)：个人目录表的字段、索引和所有者约束

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
