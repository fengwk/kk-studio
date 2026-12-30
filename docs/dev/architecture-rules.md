# 架构规则与边界

给接口加查询、给插件接工具或给表加写入点时，先确定业务归谁。能导入某个类，不代表可以写它的表；通过静态检查，也不能证明撤权后任务会停止。

## 关键跨模块边界清单

### 改 HTTP 或执行协议入口

一次请求从哪里开始做业务判断？箭头表示调用方向。

```mermaid
---
title: 请求分工
---
flowchart TD
  H["HTTP 控制器"] --> S["服务层"]
  O["执行协议操作"] --> S
  S --> W["应用服务<br>授权、锁与幂等"]
  S --> R["查询服务<br>可见性与投影"]
  W --> D["数据访问"]
  R --> D
```

Controller 与 Execution Operation 解析请求、传入受信身份并转换响应。入口不得直接持有 Repository、Ledger、JDBC 或事务管理器，不声明事务或编写业务 SQL。

应用服务控制事务并决定业务结果。查询服务要在同一快照中检查可见性并组装结果，避免检查与读取之间权限变化。[入口检查](../../scripts/dev/verify/repository/rules/composition.mjs)只识别静态引用和 SQL 字面量。沿实际调用链复核授权、加锁和重复请求的副作用，跨端用例见[端到端验收矩阵](distributed-e2e.md)。

### 新增模块依赖或接入插件

Server 的 Maven 依赖从上层指向下层（L5 → L1），但不能仅凭层号添加依赖。先查[模块直接依赖清单](../../scripts/dev/verify/repository/rules/modules.mjs)，再查包级限制。

- **Web 是唯一组合根**，负责把接口和实现装配在一起。Schema 和插件实现用 `runtime` 作用域。Web 生产代码不直接导入插件实现，不动态发现插件；只有[装配规则](../../scripts/dev/verify/repository/rules/composition.mjs)指定的文件可按类型导入指定 Harness 私有实现。全仓禁用 LangChain4j。
- **Platform 不依赖应用模块**。Platform 管理账号、个人资产及用户间的 Agent 和执行环境直授。Studio 管理协作空间（Space）、成员、目录、个人定时任务和用户工作台（Workbench）。Platform 需要空间成员资格时定义服务接口（SPI），Studio 实现，Web 装配；成员资格不能代替资产授权。[Studio](../../server/studio)（`kk-studio-product`）与 [IDE](../../server/ide)（`kk-studio-ide`）同层，生产与测试都不能相互依赖。
- **插件在构建时接入**。工具和连接检查通过公开插件 SPI 提供。插件的仓库内依赖限于 `platform-plugin-api` 和 `common`，工具契约也从允许的包取得，不能另引 Harness Runtime 或 Platform Runtime。

### 在 Platform 或 Harness 中移动 Java 类

[生产包检查](../../scripts/dev/verify/repository/rules/packages.mjs)按 `server` 各模块 `src/main/java` 的 import（含静态导入，忽略外部包）建图。包循环必须为零，没有豁免。报错会列出强连通分量中的包与具体类引用，沿引用找出反向依赖。

[Platform Runtime](../../server/platform/runtime/pom.xml) 的一级包决定层号。允许向下引用，同层按完整包名判环，不合并子包。例如 `harness.http → interaction → harness.access` 本身不是环。

| 层 | 一级包 |
| --- | --- |
| L3 编排与适配 | `harness`、`interaction`、`orchestration` |
| L2 业务 | `account`、`catalog`、`configsync`、`environment`、`pluginhost`、`settings`、`storage`、`temp` |
| L1 基础设施 | `cluster`、`events`、`i18n`、`notification`、`persistence`、`secret` |

[Harness 专项规则](../../scripts/dev/verify/repository/rules/harness.mjs)进一步限制同层引用：`platform.harness.*` 只有 `http` 子包可引用 `platform.orchestration` 和 `platform.interaction`。访问规则集中在 `platform.harness.access`，只允许 `store → access`，不允许反向引用。

修改执行引擎（Harness）时还要检查包访问、手动压缩、执行准入、执行驱动（Driver）的历史字段归属和平台提示模板归属。不要把具体驱动的私有字段判断塞进公共历史视图。

### 改浏览器或 Daemon 的包引用

- **浏览器**：功能模块不得依赖 `app`；跨功能引用按 [ESLint 配置](../../client/web/eslint.config.js)的 `featureDependencies` 核对允许的入口。这个检查要单独跑 `lint`。
- **Daemon**：[Go 分层检查](../../scripts/dev/verify/repository/rules/environment.mjs)扫描 [`environment/`](../../environment/README.md) 下非测试 Go 文件对本模块 `internal` 包的导入。入口 `cmd/kk-cli` 为 L4，内部一级包登记在 L1–L3；未登记的内部包不通过，未登记的外部入口也不能导入内部包。L2 及以上可引用同层或更低层。L1 禁止导入内部包，唯一例外是 `mux-interop` 互操作测试命令导入 Mux 库。

## 改表、查询或删除逻辑

### 谁能读写这张表

先从 [V1__schema.sql](../../server/schema/src/main/resources/db/migration/V1__schema.sql) 找表，再按[表名前缀映射](../../scripts/dev/verify/repository/rules/tables.mjs)找到唯一归属目录。新增表必须命中映射，新增列要同步写入模块的字段文档。规则扫描所有 Server 模块生产 Java 中的 SQL 字面量，不是运行时数据库授权。

| 操作 | 边界 |
| --- | --- |
| 写入 | 只允许归属目录及其子目录。`harness_*` 归 `platform.harness.store`；`space`、`schedule`、`workbench_tab` 及其下划线前缀表归 Studio；`agent_share` 归 `platform.catalog.definition`，`environment_share` 和 `mcp_server` 归 `platform.environment` |
| 跨包读取 Platform 表 | 读者也必须在 Platform 内，且读者层号 ≥ 归属层号。Work 和应用模块均不能直接读 Platform 表 |
| 私有表 | 即使层号允许，也不得跨归属目录读 `builtin_model_*`、`local_*`、`user_login_session`、`user_cli_confirmation`、`snowflake_id_worker`、`system_identity` |
| 跨模块读取 `durable_work` | 只有 Platform L3 读模型可以直接关联，其他调用方走 Work 公开查询契约 |

例如，认领后台任务时，由 Platform 在认领事务中查询本节点可服务的环境集合。Work 只按传入集合过滤任务的环境亲和性，不反查 Platform。

### 跨归属写入与清理

- **CLI 人工确认**：要求本人确认的操作不能由 Agent 自批，YOLO 也不例外。通过 [CliConfirmations](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/CliConfirmations.java) 请求确认，只返回待确认标志、请求号和 `/confirm-cli/{requestId}` 路径。请求有效期 5 分钟，发起用户登录 Web 确认后才取得一次性确认码。执行时仍要复核当前权限和目标，在业务写事务内调用 `consume`，不能先单独提交确认码消费。
- **模型组冷却**：Builtin 在模型事务中调用 Catalog 的组冷却仓储，通过[事务适配器](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/store/PostgresqlModelGroupCooldowns.java)让冷却与调用记录在同一数据库物理事务提交。`catalog` 不得反向导入 `platform.harness`。
- **Driver 私有数据**：通用 Harness 存储按注册的 Driver 存储工厂分发读写。Driver 通过 `DriverActivity` 提供活动根与等待线程的 SQL 片段，拼入同一条公共查询。深删对话分支（Thread）时通过 `DriverThreadDeletion` 生命周期清理私有行。

### 删除 Agent 或执行环境

先锁定所有者的记录并核对版本。业务拒绝不能改成软删：Agent 被其他 Agent 作为子 Agent 引用时返回 `409 IN_USE`；执行环境不是 `OFFLINE` 时返回 `409 ENVIRONMENT_ONLINE`。

通过检查后，什么时候保留数据库行？

```mermaid
---
title: 删除决策
---
flowchart TD
  A{"环境有活动任务？"} -->|是| S["软删"]
  A -->|否或删除 Agent| P["设保存点并物理删除"]
  P -->|成功| D["移除行"]
  P -->|外键冲突| R["回滚到保存点"]
  R --> S
  P -->|其他异常| E["抛出异常"]
```

只有 PostgreSQL 外键冲突 `23503` 才触发保存点回滚后软删。软删释放活跃名称；[环境仓储](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentRepository.java)还清除注册令牌摘要、绑定码摘要和绑定码有效期。对照[Agent 仓储](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/definition/AgentRepository.java)检查两条路径。

## 任务唤醒与撤权事件

**后台任务唤醒**：[Durable Work](../server/work.md#唤醒) 在写事务内通过 `NotificationBus` 登记唤醒提示，提交后才投递。监听重连时唤醒全部调度器，周期轮询也能发现漏掉的任务。执行前必须重读业务状态。

**技能包刷新**：[环境技能刷新](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/skill/EnvironmentSkillRefresh.java)在技能库变更事务内更新关联环境的版本和配置通知。提交后用独立双线程队列（容量 256）同步就绪环境。入队被拒或同步失败时记录警告；重连和新回合仍须核对完整计划。

**跨层撤权与账号恢复**：环境续租与定时任务派发根据账号资格决定是否继续。个人定时任务只使用自有 Agent 和自有环境，直授不足以取得派发资格。Harness 复核当前成员资格与资产访问权，不靠历史授权代次或通知判定。**严禁下层反向锁定上层空间**。

撤权事件在源事务内发布，提交后才调用监听器；无事务时直接调用。匹配同一事件的监听器按 `@Order` 提交任务，下列监听器共用容量 256 的单线程队列：

| 顺序 | 监听器与操作 |
| --- | --- |
| 20 | [Studio](../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/ChatSpaceRevocations.java) 复核定时任务依赖、暂停失权任务并通知变更 |
| 40 | [Harness](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/task/HarnessAccessRevocationListener.java) 复核受影响的执行，停止仍失权的任务 |

[共享派发器](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/events/PostCommitDispatcher.java)的工作线程执行短事务。入队被拒或处理失败时记录日志，不回滚源事务、不阻断后续监听器，也不自动重放。不能把后台任务的轮询恢复机制套用到撤权清理上。

## 客户端隐藏态与成员复核边界

浏览器标签页切至隐藏时，[空间路由](../../client/web/src/app/ChatSpaceRoute.tsx)将当前成员资格标为待核验，恢复可见后立即重检。复核期间[工作台](../../client/web/src/features/chat-space/ChatSpaceShell.tsx)用 React `<Activity>` 隐藏内容并阻断交互，但保留 DOM。

[IDE 窗格](../../client/web/src/features/environment/ide/VsCodePaneRenderer.tsx)通过 `isConnected` 与 `MutationObserver` 区分临时隐藏和真实移除。回归时检查两条路径：仍有权限时复用原 iframe，不重载；确认失权时立即卸载。客户端隐藏只改善使用体验，最终权限以服务端裁决和访问授权（Grant）吊销为准。

## 测试开关与控制协议文档

### 改传输契约

| 变更 | 修改源头 | 核对产物 |
| --- | --- | --- |
| HTTP | 控制器签名、响应对象及 Jackson 映射 | 前端 [`contracts.ts`](../../client/web/src/shared/api/generated/contracts.ts) |
| 控制消息 | [`control.proto`](../../server/platform/daemon-server/src/main/protocol/control.proto) 等协议定义 | Java 编译期生成，Go、浏览器 TypeScript 和二进制样例用脚本更新 |
| 能力 | [Java 资源中的 Schema](../../server/harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas) 与相关协议 | Daemon 副本、能力版本与摘要 |

能力契约变化时先递增受影响的能力版本，再运行[生成脚本](../../scripts/dev/verify/generated-contracts/write.sh)，审阅差异并更新消费者与测试。[生成说明](../../scripts/dev/verify/generated-contracts/README.md)列出工具和基线要求。修改 Daemon（含影响行为的共享模块、依赖和打包配置）还必须升级项目版本。

控制协议版本独立核对：[发布守卫](../../scripts/dev/verify/repository/release-guards.mjs)以 Java `ControlProtocolCodec.PROTOCOL_VERSION` 为准，Go `ControlProtocolVersion` 和 REGISTER 文本样例必须相同。文档中明确的控制协议版本、REGISTER 版本标记和 `protocolVersion`、`protocol_version` 赋值必须一致；不检查普通版本号。

### 给测试增加运行条件

仓库检查覆盖 Java 条件注解、直接或简单局部变量引用的环境测试开关，以及 Go 环境条件跳过。环境变量或系统属性必须有 CI 赋值，或由测试设置子进程环境。跳过提示中的赋值示例不算启用；CI 脚本按工作流与 action 中的脚本路径递归收集。平台和工具可用性跳过不在此门禁范围。

仅 `KK_STUDIO_REAL_CACHE_PROBE` 与 `KK_STUDIO_REAL_BETA_PROBE` 两个付费 Anthropic 实时探针登记为[手动例外](../../scripts/dev/verify/repository/rules/release.mjs)，命令见测试手册。

## 常用门禁命令

在仓库根目录按改动选择。第一条[仓库检查](../../scripts/dev/verify/repository/check.mjs)还覆盖包根、唯一包、`package-info`、虚拟线程等待、会话残留、建表与字段文档、文档布局与链接方向、参考说明和源码路径。它不代替规则测试、生成物比对或前端 lint。

```bash
node scripts/dev/verify/repository/check.mjs
# 改结构规则时，运行相应规则测试
node --test scripts/dev/verify/repository/tests/repository-structure.test.mjs
node --test scripts/dev/verify/repository/tests/architecture-rules.test.mjs
# 改契约时，检查生成物漂移（需要 JDK 21 和协议工具链）
env JAVA_HOME="$JAVA_HOME_21" bash scripts/dev/verify/generated-contracts/check.sh
# 改前端依赖时
npm --prefix client/web run lint
```

## 参考文档

- [Schema](../server/schema.md#所有权共享和放置)：PostgreSQL 17 唯一初始化基线、全库写权归属总账与全局建表约定

---

上级：[开发者手册](README.md) · [系统设计](../system-design.md)
