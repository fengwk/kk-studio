# Schema

[`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql) 定义 PostgreSQL 17 空库的初始结构。生产服务与隔离测试共用这份基线。**修改基线不会更新已初始化的库**。已有部署要先备份，按部署计划迁移或重建，仅修改 Flyway 校验和不会改变表结构。

50 张业务表（不含 Flyway 历史表）分别由 ChatSpace、Canvas、Platform Runtime 和 Work 写入。下表按用途列出表名；完整列定义见各模块的规格，`check.mjs` 核对文档列清单与 SQL 是否一致。

```mermaid
---
title: 写入归属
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

## 业务表清单

| 分区 | 表清单 |
| --- | --- |
| **ChatSpace（8）** | `chat_space`、`chat_space_member`、`chat_space_environment`、`chat_space_agent`、`chat_space_group`、`chat_space_item`、`chat_space_schedule`、`chat_space_schedule_run` |
| **Canvas（7）** | `canvas_document`、`canvas_group`、`canvas_node`、`canvas_resource`、`canvas_function_run`、`canvas_function_resource_pin`、`canvas_command_dedup` |
| **Platform 的 Harness 适配（10）** | `harness_session`、`harness_entry`、`harness_thread`、`realtime_subscription`、`harness_thread_command`、`harness_tool_invocation`、`harness_thread_join`、`harness_thread_stop_receipt`、`harness_execution_exit`、`harness_env_operation_exit` |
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

不同模块共享以下约定，具体约束以各表定义为准：

1. **主键、时间与 JSON 基线**：多数实体用应用生成的 UUID，关系表常用复合主键；`system_setting` 固定为 `id = 1`。时间戳使用 `timestamptz(3)`，租约与调度以数据库时钟为准。`statement_timestamp()` 取语句开始时间，部分需要检查即时状态的操作用 `clock_timestamp()`。JSON 配置的具体语义由写入模块校验。
2. **个人所有权与 NFKC 唯一命名**：个人资产表（`provider`、`model`、`agent`、`environment`）均带非空 `owner_user_id`，对外改名不影响内部 `(owner_user_id, id)` 复合外键关联。唯一名称键统一使用生成列 `lower(btrim(normalize(name, NFKC)))`；支持软删的表采用 `where deleted_at is null` 部分唯一索引，软删后立即释放同名名额。
3. **跨表保护与 `SAVEPOINT` 软删降级**：会话放置、排期等历史引用通过 `ON DELETE RESTRICT` 保护。在线环境、仍被活跃 Agent 引用的子代理不能删除。通过前置检查后，删除 Environment 或 Agent 时先建 `SAVEPOINT` 尝试物理删除；遇外键冲突（`23503`）则回滚到保存点并软删，释放名称。环境还要清除注册令牌和绑定码，Agent 则解除默认模型和指向子代理的引用。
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

这些初始化脚本不预置协作空间。账号和目录数据用稳定 UUID 重复写入，`canvas-test` 只更新 `id = 1` 的系统设置。[`FreshInstallSchemaContractTest.java`](../../server/schema/src/test/java/fun/fengwk/kkstudio/schema/FreshInstallSchemaContractTest.java) 在隔离 PostgreSQL 17 中校验 `V1__schema.sql` 的完整表清单、注释、约束与关键部分索引；[`PricingSchemaContractTest.java`](../../server/schema/src/test/java/fun/fengwk/kkstudio/schema/PricingSchemaContractTest.java) 在各自空库中验证四类 Seed 的执行。

---

上级：[Server](README.md) · [系统设计](../system-design.md)
