# Schema

[`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql) 是全仓唯一一份 PostgreSQL 17 数据库初始化基线，生产服务与所有隔离契约测试均使用同一份 SQL。基线共包含 **50 张业务表**（不含 Flyway 历史表），按架构层次与职责归属严格隔离写权。

本篇负责全库表归属总账与跨模块共享的建表约定；每张表的完整列定义分布在各所属模块的数据模型与规格文档中（ChatSpace 8 表、Canvas 7 表、Work 1 表、Platform 34 表），并由 `check.mjs` 自动核对与 `V1__schema.sql` 保持一致。

```mermaid
---
title: 50 张表归属分区（按写权模块）
---
block-beta
  columns 1

  block:apps["Server L4 · 产品应用（15 表）"]
    columns 2
    CS["ChatSpace（8）<br>chat_space*"]:::info
    CV["Canvas（7）<br>canvas_*"]:::info
  end

  block:plat["Server L3 · Platform Runtime（34 表）"]
    columns 1
    block:p3["Platform L3 · Harness 适配与 Driver（13 表）"]
      columns 2
      HR["Harness 核心与订阅（10）<br>harness_* · realtime_subscription"]
      DR["Driver 私有（3）<br>builtin_* · local_*"]
    end
    block:p2["Platform L2 · 核心业务域（20 表）"]
      columns 3
      Acc["账号认证<br>2 表"]
      Sys["系统设置<br>1 表"]
      Cat["个人目录<br>6 表"]
      Env["受管环境<br>2 表"]
      Plg["插件宿主<br>3 表"]
      Stg["对象存储<br>6 表"]
    end
    Cls["Platform L1 · 集群节点租约（1 表）：cluster_node"]
  end

  Wrk["Server L1 · Work（1 表）：durable_work"]:::ok
```

## 50 张表写权归属总账

| 分区 | 表清单 |
| --- | --- |
| **ChatSpace（8）** | `chat_space`、`chat_space_member`、`chat_space_environment`、`chat_space_agent`、`chat_space_group`、`chat_space_item`、`chat_space_schedule`、`chat_space_schedule_run` |
| **Canvas（7）** | `canvas_document`、`canvas_group`、`canvas_node`、`canvas_resource`、`canvas_function_run`、`canvas_function_resource_pin`、`canvas_command_dedup` |
| **Harness 执行内核（10）** | `harness_session`、`harness_entry`、`harness_thread`、`realtime_subscription`、`harness_thread_command`、`harness_tool_invocation`、`harness_thread_join`、`harness_thread_stop_receipt`、`harness_execution_exit`、`harness_env_operation_exit` |
| **Driver 私有（3）** | `builtin_model_invocation`、`local_thread_binding`、`local_turn_execution` |
| **账号认证（2）** | `studio_user`、`login_session` |
| **系统设置（1）** | `system_setting` |
| **个人目录（6）** | `provider`、`model`、`model_group_member`、`model_group_cooldown`、`agent`、`agent_subagent` |
| **受管环境（2）** | `environment`、`environment_connection` |
| **插件宿主（3）** | `plugin_configuration`、`plugin_credential`、`plugin_auth_attempt` |
| **对象存储（6）** | `storage_blob`、`storage_upload`、`storage_image_model_view`、`storage_object_cleanup`、`session_blob_ref`、`session_temp_archive` |
| **集群节点租约（1）** | `cluster_node`（Platform L1 集群租约） |
| **持久任务调度（1）** | `durable_work`（Work 模块独占写入） |

## 所有权、共享和放置

全库所有表共用以下五项数据库级不变量与建表约定：

1. **主键、时间与 JSON 基线**：实体主键统一由应用生成 UUID，关系表采用业务复合主键。时间戳统一为 `timestamptz(3)`（毫秒精度，涉及租约与调度时刻一律取 PostgreSQL `statement_timestamp()`）。结构化扩展载荷以 JSON object 落库，详细语义由拥有写权的模块校验。
2. **个人所有权与 NFKC 唯一命名**：个人资产表（`provider`、`model`、`agent`、`environment`）均带非空 `owner_user_id`，对外改名不影响内部 `(owner_user_id, id)` 复合外键关联。唯一名称键统一使用生成列 `lower(btrim(normalize(name, NFKC)))`；支持软删的表采用 `where deleted_at is null` 部分唯一索引，软删后立即释放同名名额。
3. **跨表保护与 `SAVEPOINT` 软删降级**：跨模块历史引用（如会话放置、排期、上传回执对 `environment` 或 `agent` 的外键）默认采用 `ON DELETE RESTRICT`。删除资产时先在事务内建 `SAVEPOINT` 尝试物理删除；命中外键冲突（`23503`）后回滚保存点自动降级软删并清空凭据与活跃名额。
4. **同级排序与全局单次放置**：支持同级重排的目录与分组表使用 `UNIQUE NULLS NOT DISTINCT ... DEFERRABLE INITIALLY DEFERRED` 延迟唯一约束，允许在单事务内无冲突交换顺序。需要跨多态列保证全局唯一放置的表通过生成列 `coalesce(...)` 作主键。
5. **路径隔离与只存摘要**：正式对象存储与宿主机临时上传回执通过 `storage_upload.upload_kind`（`BLOB` / `TEMP`）分列约束隔离。登录会话令牌、环境注册令牌与一次性绑定码在库内只存 SHA-256 哈希摘要，绝不落明文。

## Seed 与自动化验证

生产环境仅加载 `classpath:db/migration`（唯一基线 [`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql)），不预置账号、个人目录或空间。测试与本地隔离环境按需附加 `classpath:db/seed/<profile>`：

| 目录 | 文件与用途 |
| --- | --- |
| `disposable` | [`R__disposable_admin_seed.sql`](../../server/schema/src/main/resources/db/seed/disposable/R__disposable_admin_seed.sql)：预置公开本地测试账号 `kkstudio` / `kkstudio` |
| `e2e` | [`R__e2e_seed.sql`](../../server/schema/src/main/resources/db/seed/e2e/R__e2e_seed.sql)：预置测试账号的 Provider、Model、BuiltinAgent、测试 Environment 与工具审批覆盖（可与 `disposable` 联用） |
| `fixture` | [`R__fixture_seed.sql`](../../server/schema/src/main/resources/db/seed/fixture/R__fixture_seed.sql)：供集成测试加载离线 stub Provider、Model 与 Agent |
| `canvas-test` | [`R__canvas_test_seed.sql`](../../server/schema/src/main/resources/db/seed/canvas-test/R__canvas_test_seed.sql)：缩短 Canvas 测试栈上传超时（需账号时联用 `disposable`） |

四类 Seed 均使用稳定 UUID 做幂等更新，不删除已被引用的资产，且不预置协作空间。[`FreshInstallSchemaContractTest.java`](../../server/schema/src/test/java/fun/fengwk/kkstudio/schema/FreshInstallSchemaContractTest.java) 在隔离 PostgreSQL 17 中校验 `V1__schema.sql` 的完整表清单、注释、约束与关键部分索引；[`PricingSchemaContractTest.java`](../../server/schema/src/test/java/fun/fengwk/kkstudio/schema/PricingSchemaContractTest.java) 在各自空库中验证四类 Seed 的执行。

---

上级：[Server](README.md) · [系统设计](../system-design.md)
