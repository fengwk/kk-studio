# 架构规则与边界

跨模块修改前，先确定谁维护数据、谁可以调用谁、变更后谁要重新检查权限。依赖方向与表归属由脚本检查；事务时序、失权和恢复行为还要靠代码审查与定向测试验证。

```mermaid
---
title: 检查范围
---
block-beta
  columns 2
  Gate["check.mjs 仓库结构门禁"]:2
  M["Maven 单向依赖<br>L5 → L4 → L3 → L2 → L1"]
  P["Platform 三层隔离<br>L3 → L2 → L1（同层无环）"]
  T["全库表写权归属检查"]
  Col["建表约定与字段文档检查"]
  S["构建期插件 SPI 隔离"]
  DAG["文档布局 / 链接与三角色 DAG<br>参考说明与源码路径"]
  H["Harness 边界<br>包访问 / 分层 / 压缩 / 执行准入<br>Driver 历史与提示模板归属"]
  W["Web 与 Platform 组合边界<br>唯一组合根 / 禁用 LangChain4j"]
  E["Environment Go 四层依赖检查"]:2
  Q["结构与代码卫生<br>包根 / package-info / 唯一包<br>虚拟线程 / 会话残留 / 发布守卫"]:2
  FE["Client Web 静态分层门禁<br>client/web/eslint.config.js"]:2
```

## 测试开关与控制协议文档

`check.mjs` 检查 Java 条件注解、直接或简单局部变量引用的环境测试开关，以及 Go 环境条件跳过。环境变量或系统属性必须有 CI 赋值，或由测试设置子进程环境。跳过提示中的赋值示例不算启用；CI 脚本按工作流与 action 中的脚本路径递归收集。平台和工具可用性跳过不在此门禁范围。

付费 Anthropic 实时探针仅允许 `KK_STUDIO_REAL_CACHE_PROBE` 与 `KK_STUDIO_REAL_BETA_PROBE` 手动运行，原因在 `check.mjs` 的发布守卫中登记，命令见测试手册。

控制协议版本以 Java Codec 常量为准，Go 常量必须相同。文档中明确的控制协议版本、REGISTER 的版本标记和 `protocolVersion`、`protocol_version` 字段必须一致；不检查普通版本号。

## 任务唤醒与撤权事件

- **后台任务唤醒**：[Durable Work](../server/work.md#唤醒) 在写事务内通过 `NotificationBus` 登记唤醒提示，提交后才投递。监听重连时唤醒全部调度器，周期轮询也能发现漏掉的任务。执行前必须重读业务状态。
- **跨层撤权与账号恢复**：账号只维护自身状态和登录会话，环境续租与排期派发根据账号资格决定是否继续。Harness 通过只读 SPI 批量核对成员和共享关系，通知不作为资格依据。**严禁下层反向锁定上层空间**。

撤权事件在源事务内发布，提交后才调用监听器；无事务时直接调用。监听器的顺序只决定提交任务的顺序，不保证两个队列的完成顺序：

1. 技能刷新（`@Order(10)`）在调用线程解析受影响环境，交给独立的双线程有界队列。新回合仍须自行同步所选技能。
2. ChatSpace（`@Order(20)`）与 Harness（`@Order(40)`）依次向同一单线程有界队列提交清理和停止失权任务的请求。工作线程执行短事务，入队被拒或处理失败时记录日志，不回滚源事务、不阻断后续监听器，也不自动重放。

## 关键跨模块边界清单

| 边界主题 | 硬性规则与维护要点 |
| --- | --- |
| **生产代码包循环数为 0** | [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 按 import（含静态导入，忽略外部包）对 `server` 下所有模块的 `src/main/java` 建包图并用强连通分量判定，报错列出循环中的包与具体类引用，不设豁免名单 |
| **Platform 内部 L3 → L2 → L1** | [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 校验 [`server/platform/runtime`](../../server/platform/runtime/pom.xml) 的 17 个一级包严格按 `L3 (harness/interaction/orchestration) → L2 (account/catalog/configsync/environment/pluginhost/settings/storage/temp) → L1 (cluster/events/i18n/notification/persistence/secret)` 单向依赖。同层按完整 Java 包名判环，不把子包合并为一级包。例如 `harness.http → interaction → harness.access` 是允许的单向依赖 |
| **Environment Go 四层依赖** | [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 检查 [`environment/`](../../environment/README.md) 下非测试 Go 文件对本模块 `internal` 包的导入。L2 及以上可依赖同层或更低层；未登记的 `internal` 一级包不通过检查。L1 不导入内部包，唯一例外是 Mux 互操作测试命令对 Mux 库的导入。 |
| **HTTP 与执行协议入口** | Controller 与 Execution Operation 负责解析请求、传入受信身份并转换响应。应用服务负责授权、事务、锁、幂等与业务结果；查询服务在同一快照中完成可见性检查与数据投影。入口不得直接持有 Repository、Ledger、JDBC 或事务管理器，不声明事务或编写业务 SQL。仓库脚本检查静态引用与 SQL 字面量；权限、锁和重复副作用还需沿实际调用链复核，见[端到端验收矩阵](distributed-e2e.md) |
| **Web 负责装配** | 按[模块依赖规则](../../scripts/dev/verify/repository/rules/modules.mjs)声明依赖，Web 对 Schema 和插件实现使用 `runtime` 作用域。Web 生产代码不直接导入插件实现，不动态发现插件。Harness 私有实现只可由[装配规则](../../scripts/dev/verify/repository/rules/composition.mjs)指定的文件按类型导入 |
| **Platform 不依赖应用模块** | Platform 不依赖任何 `server/apps/*`；空间是平台协作范围，Platform 定义空间关系 SPI 并执行空间授权，ChatSpace 实现该 SPI 并提供空间数据存储，最终在 Web 装配 |
| **模型组冷却同事务提交** | Builtin 模型事务与 Catalog 组冷却仓储共享同一数据库物理事务提交冷却与调用记录；`catalog` 包严禁反向导入 `platform.harness` |
| **资产删除软删降级** | Agent 被其他 Agent 引用时拒绝删除（`409 IN_USE`），在线 Environment 拒绝删除（`409 ENVIRONMENT_ONLINE`）。有活动 Work 的环境直接软删。其余情况下尝试物理删除，遇到外键冲突（`23503`）才回滚至 PostgreSQL 保存点并改为软删。软删释放活跃名称，环境还会清除注册令牌和绑定码摘要及绑定码有效期 |
| **Driver 私有表隔离** | 通用 Harness 存储按注册的 Driver 存储工厂分发私有表读写，Thread 深删通过 `DriverThreadDeletion` 生命周期清理私有行 |
| **Harness 平台包分层** | `platform.harness.*` 除 `platform.harness.http` 外不得引用 `platform.orchestration` 与 `platform.interaction`；`platform.harness.store → platform.harness.access` 单向；`harness_*` 表写入只允许 `platform.harness.store`。访问规则集中在 `platform.harness.access`，Driver 活动根与等待线程 SQL 片段由 `DriverActivity` 提供并在同一条公共查询中拼接 |
| **插件 SPI 隔离** | 插件通过公开 SPI 提供工具或连接检查，仅允许依赖 `platform-plugin-api`、`common` 与公开工具契约，不依赖 Platform Runtime 或 Harness Runtime |
| **SQL 表归属门禁** | 检查 `server` 所有模块 `src/main/java` 下的 SQL 字面量。每张表按[表名与包目录映射](../../scripts/dev/verify/repository/rules/tables.mjs)确定唯一归属；写入只允许归属包目录内；跨包读表只允许 Platform 内读取方层 ≥ 归属包层的非私有表，只有 Platform L3 的读模型可额外关联 `durable_work`，其余模块通过 Work 公开查询契约读取；私有表（`builtin_model_*`、`local_*`、`login_session`、`system_identity`）不允许跨包读取；Platform 之外模块不得读取 Platform 表；`work` 不读取任何 Platform 表；Platform 在认领的同一事务内查询本节点可服务的环境集合，Work 仅据此过滤亲和性 |
| **生成物单一来源** | Server 接口生成前端 [`contracts.ts`](../../client/web/src/shared/api/generated/contracts.ts)；[`control.proto`](../../server/platform/daemon-server/src/main/protocol/control.proto) 等协议定义生成各端代码；[能力 Schema](../../server/harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas) 从 Java 资源同步到 Daemon。用 [`generated-contracts/check.sh`](../../scripts/dev/verify/generated-contracts/check.sh) 检查副本是否一致 |

## 客户端隐藏态与成员复核边界

浏览器标签页切至隐藏时，空间路由将当前成员资格标为待核验，恢复可见后立即重检。复核期间界面用 React `<Activity>` 隐藏工作台并阻断交互但保留 DOM；IDE 窗格通过 `isConnected` 与 `MutationObserver` 区分「临时隐藏」与「真实移除」，确认仍具权限时复用原 iframe 不重载，确认失权则立刻卸载。客户端隐藏只为体验优化，最终权限始终以服务端裁决与 Grant 吊销为准。

## 常用门禁命令

```bash
node scripts/dev/verify/repository/check.mjs
node --test scripts/dev/verify/repository/tests/repository-structure.test.mjs
bash scripts/dev/verify/generated-contracts/check.sh
npm --prefix client/web run lint
```

## 参考文档

- [Schema](../server/schema.md#所有权共享和放置)：PostgreSQL 17 唯一初始化基线、全库写权归属总账与全局建表约定

---

上级：[开发者手册](README.md) · [系统设计](../system-design.md)
