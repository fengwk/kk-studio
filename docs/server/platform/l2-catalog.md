# L2 个人能力目录

个人能力目录（源码位于 [`server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog`](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog)）管理归属于单个用户的上游模型源（`Provider`）、单模型与模型组（`Model` / `ModelGroup`）以及智能体定义（`Agent` 与子代理委派边），同时为运行期提供冻结工具目录契约。

## 实体关系与所有权规则

```mermaid
---
title: Catalog 实体关系
---
erDiagram
  USER ||--o{ PROVIDER : owns
  USER ||--o{ MODEL : owns
  USER ||--o{ AGENT : owns
  PROVIDER ||--o{ MODEL : backs_single_model
  MODEL ||--o{ GROUP_MEMBER : groups
  MODEL ||--o{ GROUP_COOLDOWN : tracks
  MODEL ||--o{ AGENT : default_model
  AGENT ||--o{ AGENT_SUBAGENT : delegates_to
```

- **个人独立命名空间**：`Provider`、`Model`（单模型与模型组共用）与 `Agent` 均强归属单个 `owner_user_id`，名称归一化键在个人名下唯一。对外接口按名称寻址，数据库内部全部使用 `(owner_user_id, id)` 复合外键关联——其中 `Model` 支持安全改名而不破坏下游引用，`Provider` 与 `Agent` 名称创建后不可变。
- **统一乐观锁与固定锁序**：所有修改与删除均校验 `expectedVersion`（CAS）。涉及多表的互斥写入固定遵循 **`Agent → Provider → 单 MODEL（UUID 升序）→ GROUP → 成员与冷却从属行`** 锁顺序，杜绝死锁。

## Provider、Model 与 Model Group

- **Provider**：保存协议类型（`openai`、`openai_responses`、`anthropic`、`google`）、`baseUrl`、超时与可选 HTTP 重试状态码覆盖（`null` 继承系统设置，空数组禁用重试）。凭据通过 `SecretUpdate`（`KEEP`/`SET`/`CLEAR`）写入，读取接口仅返回 `{configured}` 布尔状态。提供 `/remote-models` 经出站安全策略拉取远端模型列表；若修改 `baseUrl` 会使名下已存模型的提示缓存档位失效，则直接拒绝修改。

| 类型 | 关键约束与行为 |
| --- | --- |
| **单模型（`MODEL`）** | 绑定同所有者 `Provider` 与上游 `modelId`，维护推理/工具/模态能力、有序变体（`variants` / `defaultVariant`）、提示缓存档位（可实时探测 `/capabilities`）与多档位价格规则（计价规则见 [Harness Model](../harness/model.md#用量与计价)） |
| **模型组（`GROUP`）** | 不绑定 Provider，按位置顺序组合同所有者的 `MODEL` 成员（禁止嵌套组，并按 `(组, 成员模型, 变体)` 唯一约束禁止重复组合，允许同一单模型的不同变体入组）；策略含 `fallbackStatusCodes`（400–599）与 `cooldownSeconds`（`0` 表示仅本次切下一个成员不写冷却）。公开能力为所有成员能力的只读交集摘要 |

模型组更新仅在有序的 `(成员模型, 变体)` 列表发生变化时重建成员行。每次组版本更新仍清除旧冷却：冷却绑定 `(组, 成员, 变体, group_version)`，不会跨版本生效。

## Agent 定义、委派与直接删除

- **双执行驱动模型**：
  - `builtin`：指定同所有者 `defaultModelId`（单模型或模型组），配置变体、系统提示词、工具列表、技能与同所有者子代理列表（禁止自环）。
  - `local`：无默认模型与系统提示词，配置原生 `runtime`（`claude`、`codex`、`opencode`、`pi`、`antigravity`）、可选模型与思考强度、`nativeAgent`（仅 `claude`）及 `launchArgs`（`pi` 不接受）。
- **委派更新**：子代理按集合比较，仅插入新增的边、删除移除的边。集合不变时不写委派关系；只对移除的边发出 `AgentDelegationRemoved`。
- **直接删除与外键软删降级**：Agent 不再有「归档/恢复」中间态，删除接口（`DELETE /api/platform/agents/{name}?expectedVersion=`）按三步完成：
  1. 若仍被其他活跃 Agent 引用为子代理，直接拒绝并返回 **`409 IN_USE`**；
  2. 在短事务内开启数据库 `SAVEPOINT` 尝试物理删除。若命中历史定时排期或会话的外键约束（`ON DELETE RESTRICT`），回滚保存点并自动降级为软删除：写入 `deleted_at`、清空 `default_model_id` 并删除其出向子代理边，绝不阻塞旧模型或原下属子代理的清理。
  3. 部分唯一索引（`where deleted_at is null`）立即释放同名名额，提交后发出 `AssetUnavailable(AGENT)` 事件驱动各层异步清理共享、暂停排期并停止失权运行。
- **空间共享统计**：通过 L2 定义、由 ChatSpace 实现的只读 SPI 读取 Agent 被共享的活跃空间数。

## 运行时工具目录契约与 HTTP 入口

- **冻结工具目录校验**：`catalog/tool` 定义与插件宿主解耦的工具查询接口（由 L2 `pluginhost` 实现）和冻结绑定校验器，执行前严格核对工具定义、贡献者与环境需求，防止定义漂移后按旧参数误执行。
- **HTTP 入口**：`/api/platform/providers`、`/api/platform/models`、`/api/platform/agents` 提供完整个人目录 CRUD；`/api/platform/agent-summaries`、`/api/platform/model-summaries`、`/api/platform/model-catalog` 与 `/api/platform/tools` 提供只读轻量投影与目录查询。

## 参考文档

- [Platform 数据模型](data-model.md)：Platform 持久化表的分层归属、索引约束与完整字段结构
- [Harness Model](../harness/model.md)：无状态多协议模型适配（OpenAI / Anthropic / Gemini）、SSE 守卫与按次计价

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
