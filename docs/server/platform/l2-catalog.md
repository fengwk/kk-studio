# L2 个人能力目录

在[个人能力目录](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog)中，配置 Builtin Agent 要先选单模型或模型组，Server 再通过单模型绑定的上游服务（Provider）调用模型。Local Agent 直接选择执行环境上的原生程序，不绑定目录里的默认模型。

## 实体关系与所有权规则

```mermaid
---
title: 目录实体
---
erDiagram
  USER ||--o{ PROVIDER : 拥有
  USER ||--o{ MODEL : 拥有
  USER ||--o{ AGENT : 拥有
  PROVIDER |o--o{ MODEL : 单模型绑定
  MODEL |o--o{ AGENT : 默认模型
  MODEL ||--o{ GROUP_MEMBER : 组与成员
  MODEL ||--o{ GROUP_COOLDOWN : 组内冷却
  AGENT ||--o{ AGENT_SUBAGENT : 委派
  USER ||--o{ SKILL_REPOSITORY : 拥有
  SKILL_REPOSITORY ||--o{ SKILL : 提供
  AGENT ||--o{ AGENT_SKILL : 勾选
  SKILL ||--o{ AGENT_SKILL : 引用
```

单模型和模型组都保存在 `MODEL` 中。只有单模型直接绑定 Provider，只有 Builtin Agent 需要默认模型。

- **名称与引用。** 每个用户分别管理 Provider、Model 和 Agent，Provider 与 Model 的归一化名称在个人的同类资产中唯一，单模型与模型组共用名称；Agent 在同一用户的同一环境内名称唯一，内置 Agent 的空环境单独成组。Agent 的读取、修改与删除接口按 ID 寻址，Provider 与 Model 管理接口按名称寻址，库内用 ID 关联，复合外键限制关联双方属于同一用户。Model 改名不影响引用，Provider 与 Agent 名称创建后不可改。
- **统一乐观锁与固定锁序**：所有修改与删除均校验 `expectedVersion`（CAS）。涉及多表的互斥写入固定遵循 **`Agent → Provider → 单 MODEL（UUID 升序）→ GROUP → 成员与冷却从属行`** 锁顺序，避免逆序等待。

## Provider、Model 与 Model Group

- **Provider**：保存协议类型（`openai`、`openai_responses`、`anthropic`、`google`）、`baseUrl`、模型调用总超时与空闲超时（`null` 使用产品默认值）以及可选 HTTP 重试状态码白名单（`null` 继承系统设置，空数组禁用重试）。`baseUrl` 可为空，表示尚未配置。非空时在保存（创建、更新、导入）阶段即校验，必须为包含主机的 `http` 或 `https` 地址，不得包含用户信息、查询参数或片段。端口可省略，显式指定时必须在 `1` 到 `65535` 之间（含两端）。凭据通过 `SecretUpdate`（`KEEP`/`SET`/`CLEAR`）写入，读取接口仅返回 `{configured}` 布尔状态。提供 `/remote-models` 经出站安全策略拉取远端模型列表。若修改 `baseUrl` 会使名下已存模型的提示缓存档位失效，则直接拒绝修改。

| 类型 | 关键约束与行为 |
| --- | --- |
| **单模型（`MODEL`）** | 绑定同所有者 `Provider` 与上游 `modelId`，维护推理/工具/模态能力、有序变体（`variants` / `defaultVariant`）、提示缓存档位（可实时探测 `/capabilities`）与多档位价格规则（计价规则见 [Harness Model](../harness/model.md#用量与计价)） |
| **模型组（`GROUP`）** | 不绑定 Provider，按位置顺序组合同所有者的 `MODEL` 成员（禁止嵌套组，并按 `(组, 成员模型, 变体)` 唯一约束禁止重复组合，允许同一单模型的不同变体入组）；策略含 `fallbackStatusCodes`（400–599）与 `cooldownSeconds`（`0` 表示仅本次切下一个成员不写冷却）。公开能力为所有成员能力的只读交集摘要，成员之间必须有共同输入模态 |

修改单模型时，若删除仍被 Agent 或模型组引用的变体，或使任一所属模型组失去共同输入模态，返回 **`409 IN_USE`**，不保存任何修改。

单模型的上游标识存于 `model.upstream_model_id`，与逻辑名称独立。两种模型均使用 `model.config jsonb`：`MODEL` 保存能力、变体与计价，`GROUP` 保存降级与冷却策略；成员只存于 `model_group_member`。删除模型组时由数据库级联清除成员及其冷却记录。

模型组更新仅在有序的 `(成员模型, 变体)` 列表发生变化时重建成员行。组版本更新后旧冷却按版本失效，不显式删除；成员行删除时由数据库级联清除冷却：冷却记录以 `(组, 成员, 变体)` 为主键，另存 `group_version`，只对同版本生效。

## Agent 定义、委派与直接删除

- **双执行驱动模型**：
  - `builtin`：指定同所有者 `defaultModelId`（单模型或模型组），配置变体、系统提示词、工具列表、技能与同所有者子代理列表（禁止自环）。
  - `local`：无默认模型与系统提示词，绑定 `environmentId` 和该主机的 `runtime`，可配置模型、思考强度、`nativeAgent`（仅 `claude`）、`launchArgs` 和平台技能。该绑定存于 `agent.environment_id`，通过同所有者复合外键关联环境。Builtin 的环境列为空，Local（含软删除行）的环境列必填。环境软删除后保留原绑定，直到所有者重新绑定；物理删除被引用环境会被拒绝。该绑定不授予环境使用权。
- **技能选择**：两个驱动均按顺序引用所有者技能库的技能 ID，另有默认关闭的项目技能开关。同名时项目优先。技能选择与工具权限相互独立。内置 Agent 即使没有启用任何工具，也将宿主返回的非空技能清单写入系统提示词。提示词列出名称、说明和位置，不预载正文，也不指定打开 `SKILL.md` 的工具。本地 Agent 需选择支持追加系统提示词的运行时（`codebuddy`、`devin` 在保存时拒绝）。
- **子 Agent 引用**：关系表持久化 Agent ID，改名不会改变引用。一个父 Agent 内模型可见的子 Agent 名称必须唯一；本地子 Agent 的绑定必须与父执行环境一致。保存时校验可确定的冲突，执行委派时再次校验本地子 Agent 与父执行环境一致，失败返回 `LOCAL_ENVIRONMENT_MISMATCH`。冻结列表中的名称只供模型选择，目标身份使用冻结的 Agent ID。
- **展示投影**：Agent 列表携带绑定环境的 ID、名称与在线状态。线程的 Agent 名称按当前目录解析 Agent 身份引用，模型显示名与上下文上限按当前 Agent 配置与模型目录按模型 ID 批量解析，环境名称按执行身份中的环境 ID（尚无执行身份时为空）批量读取，不按 Agent 名称反查。Agent 或模型只有被删除或不存在时才没有展示值，所有者账号停用不影响名称展示。
- **导入和导出**：配置文件使用 `environmentName` 表示 Local 绑定，先导入环境再按名称解析为 ID。本地 Agent 的选择、冲突检测和排序键是「环境名/Agent 名称」，内置 Agent 的键仍为名称。子 Agent 的可移植引用中，内置 Agent 写名称，本地 Agent 写 `{name, environment}`，导入后解析为 ID。仅名称的引用优先匹配文档内的内置 Agent；文档内仅有一个同名本地定义时也可解析，多个同名本地定义必须明确环境。格式标识为 `kk-studio-user-config-v1`。不导出宿主机程序、仓库、令牌和技能文件。`skills` 按名称和选择顺序导出，`useProjectSkills` 仅在开启时写入。导入按当前用户技能库的名称精确解析，缺失项单独列入跳过清单，确认部分导入时保留 Agent 和其余技能。导出清单仅提供可选择条目：绑定环境已删除的本地 Agent，以及直接或间接引用它的父 Agent，不进入清单；不影响其他条目的列出、单独导出、全选导出和导入预检。显式请求导出这些条目时返回 `AGENT_ENVIRONMENT_UNAVAILABLE`，提示先重新绑定环境。软删除环境的真实名称仅用于识别原引用，不导出该环境，也不将本地引用降为同名内置 Agent。
- **委派更新**：子代理按集合比较，仅插入新增的边、删除移除的边。集合不变时不写委派关系；只对移除的边发出 `AgentDelegationRemoved`。
- **直接删除与外键软删降级**：删除接口（`DELETE /api/platform/agents/{id}?expectedVersion=`）按三步完成：
  1. 若仍被其他活跃 Agent 引用为子代理，直接拒绝并返回 **`409 IN_USE`**；
  2. 在短事务内开启数据库 `SAVEPOINT` 尝试物理删除。若命中历史定时排期或会话的外键约束（`ON DELETE RESTRICT`），回滚保存点并自动降级为软删除：写入 `deleted_at`、清空 `default_model_id` 并删除其技能引用和出向子代理边，绝不阻塞旧模型或原下属子代理的清理。
  3. 部分唯一索引（`where deleted_at is null`）立即释放同名名额，`AssetUnavailable(AGENT)` 的监听器在提交后清理共享、暂停排期并停止失权运行。
- **空间共享统计**：通过 L2 定义、由 ChatSpace 实现的只读 SPI 读取 Agent 被共享的活跃空间数。

## 个人技能库

Studio 从用户指定的 Git 仓库预览技能，只保存用户选中的路径。一个仓库的所有技能来自同一次提交，每个技能包持有一个存储引用。更新同一路径保留 ID，因此改名不会丢失 Agent 的选择。删除路径前展示引用它的 Agent；确认后同时移除引用、递增受影响 Agent 的版本并释放旧包。删除整个仓库不需要再访问上游。Agent、Agent 技能引用与子代理关系只由 Agent 领域仓储写入。删除技能时在同一事务内先移除 Agent 技能引用并递增受影响 Agent 版本，再删除技能行。

Server 只从公网 HTTPS 地址读取提交树，不检出工作区或执行仓库脚本。私有仓库的令牌只交给 Server，Daemon 只收到技能包。技能脚本会在使用它的环境中运行；共享 Agent 时也允许把所选技能安装到该空间的环境。`SKILL.md` 的 `name` 按既有标识规则拒绝 U+0000，`description` 入库前将 U+0000 替换为 U+FFFD。具体请求和限制见[技能库与同步规格](l3-harness-platform-spec.md)。

## 运行时工具目录契约与 HTTP 入口

- **工具目录校验**：工具目录是进程内固定的 `HarnessCatalog`（与插件快照无关），配冻结绑定校验器；执行前按当前 Agent 核对工具与子 Agent 权限，并严格核对工具定义与环境需求，防止定义漂移后按旧参数误执行。
- **HTTP 入口**：`/api/platform/providers`、`/api/platform/models`、`/api/platform/agents` 提供个人目录的列出、新建、更新与删除；`/api/platform/skill-repositories` 管理个人技能库；`/api/platform/model-catalog` 提供模型目录分页查询，并通过 `POST /api/platform/model-catalog/refresh` 刷新目录；`/api/platform/tools` 提供只读工具目录（每条精确返回 `name` 与 `description`）。

## 参考文档

- [Platform 数据模型](data-model.md)：Platform 持久化表的分层归属、索引约束与完整字段结构
- [Harness Model](../harness/model.md)：无状态多协议模型适配（OpenAI / Anthropic / Gemini）、SSE 守卫与按次计价

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
