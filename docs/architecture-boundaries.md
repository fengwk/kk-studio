# 架构边界核查

[系统设计](system-design.md)描述模块应该负责什么。修改跨模块行为时，优先看两件事：一个模块能否改变另一个模块的对外行为，以及二者是否必须共享同一笔事务。包的行数和双向导入可以帮助定位，不能单独回答这两个问题。

## 通知提示与调度边界

[Durable Work](modules/work.md#唤醒)通过事务感知的 `NotificationBus` 发布到期 Work 提示：payload 是 Work 类型，当前 `THREAD` / `TOOL` / `MODEL` 由 Harness 处理，`CANVAS_RUN` 由 Canvas 处理，`SCHEDULE` 由当前 Workspace 定时调度器处理；未知类型忽略。LISTEN 重连时唤醒所有已装配调度器，周期 poll 继续运行。提示在事务提交后发送，但属于尽力通知，不保证发现静默丢失；任务事实仍由数据库 Work 行保存。

总线统一接收控制类通知。系统设置、Environment、Plugin 配置以及 Workspace / Canvas 失效由各自的写入事务直接发出 PostgreSQL 通知。

## 切换浏览器标签会重载 IDE 文档

**当前缺陷：普通标签切换不等于关闭 IDE 窗格。** [空间路由](../frontend/src/app/WorkspaceRoute.tsx#L101-L124)在页面转为隐藏时就把成员资格标记为待核验，转回可见才发起复核。[WorkspaceShell](../frontend/src/features/workspace/WorkspaceShell.tsx#L56-L71)因此把工作台放进隐藏的 React `Activity`。React 清理子组件的 Effect；[IDE renderer 的清理回调](../frontend/src/features/environment/ide/VsCodePaneRenderer.tsx#L58-L66)调用 [releaseFrame](../frontend/src/features/environment/ide/useIdeClaimReconciliation.ts#L865-L883)，清掉单次入口地址和加载状态。复核成功后，虽然还是原 view 和原 WebSocket，已没有可复用的文档入口，于是重新 `resume`、bootstrap。恢复的是原远端视图，不代表新建了 Daemon 窗口；被销毁的是浏览器 iframe 文档。

在 Chromium 158 的两个真实标签页上，用当前生产前端代码和模拟 API／工作台复现：一次短暂切出切回，顶层页面导航 0 次，应用事件 WS 始终只有 1 条；原 iframe 在后台即脱离 DOM，回到前台后新增 1 次 `resume`、1 次 bootstrap，编辑器内存标记不再存在。这排除了此复现需要 Chrome 丢弃标签、cookie 到期或 Daemon 回收的解释；并未测量真实 code-server 的未保存文件是否丢失。

**修复边界：复核时遮住并禁止操作，不能把遮住当成释放。** 隔离对照只换成稳定 DOM 容器，保留原成员复核：同样切标签，仍多一次成员请求，但 iframe 的 `Document` 和内存标记不变，额外 `resume`、bootstrap 均为 0。模拟复核返回不再是成员时，待核验期间隐藏且不可交互，确认后工作区与 iframe 均卸载。这个对照不代替服务端授权；正式实现还须阻止待核验期间的宿主命令、失权时撤销相应订阅／流。正向回归必须穿过真实 Workspace 权限门与 IDE renderer 并检查 `contentDocument`，只断言 `viewId` 相同或输入框节点还在会漏报。主页面真的被丢弃、用户换账号、视图或 Daemon 换代则是不同的恢复路径。

## 会让两个模块一起改的依赖

| 边界 | 现在的依赖及后果 |
| --- | --- |
| Catalog 与 Harness | [Builtin 私有模型事务](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/store/PostgresqlModelTransaction.java)通过同一 PostgreSQL 事务连接组冷却与模型状态提交；[组冷却仓储](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/model/GroupCooldownRepository.java)只接收平台适配层的具体事务类型，不将通用 Harness 事务下传到 Builtin 实现。 |
| Catalog 与 Workspace | [删除 Agent](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/definition/AgentService.java)按三个 Workspace 外键名把数据库拒绝映射为资源占用。即使引用关系不变，单独改约束名也会让本应返回的 409 变成未处理异常。调整映射不能去掉数据库对并发删除的保护。 |
| Driver 与内核 | [Driver 回调](../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/spi/driver/AgentDriver.java)同时收到 `DriverCommit` 和完整事务；[Builtin 响应写入](../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelOutcomeAppender.java)直接通过事务插入公共 Entry。两条入口在同一事务内，提交接口本身却无法限制写入范围。注册表可容纳多个 Driver；[生产 PostgreSQL Store](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlHarnessStore.java)只装配一个 Driver 私有存储工厂。 |
| 插件 SPI 与 Harness 解耦 | [PluginInstance](../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginInstance.java)通过类型化贡献提供独立 `PluginTool` 与产品能力，不依赖 Harness Runtime。Media、OpenCLI、ComfyUI 只声明其 Canvas 能力；MiniMax Mavis 的 PluginTool 由平台按插件 ID 管理，不并入 Harness Contributor 目录。 |
| SQL 与表归属门禁 | [仓库检查](../scripts/dev/verify/repository/check.mjs)把 `environment*` 的读写放给整个 Platform Runtime；`durable_work` 则登记在 Harness 适配包，扫描范围没有纳入真正执行写入的 `work` 模块。环境亲和性 claim 需要在同一条 SQL 内读取 `environment_connection`，这个只读例外不需要跨包写权限。 |

## 如何解读依赖图

- **Platform**：以生产 Java `import` 为边、按 `platform/runtime` 的 17 个一级子包聚合，有 9 个子包互相可达、8 对直接双向导入。九个子包包括 Catalog、Harness、Environment、Cluster、Interaction、Settings、Orchestration、Plugin Host 和 Storage。图里既有组冷却仓储这种实现依赖，也有[声明一个 Bean](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/server/EnvironmentServerConfiguration.java)形成的装配边。这个图不是 Maven 依赖环，也不表示 Spring 无法启动。
- **Web 和产品模块**：[浏览器事件通道](modules/web.md)是 Web 的职责；[Environment 路由服务](../web/src/main/java/fun/fengwk/kkstudio/web/environment/cluster/EnvironmentRuntimeRoutingService.java)选择用什么租约读状态或更新，才是值得单独审视的平台规则。Workspace 对 Canvas 生命周期的依赖是[明确的产品接口](modules/canvas.md#持久化与读模型)；不一致之处是 [CanvasDocuments](../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasDocuments.java)在[声明无 Spring/JDBC 的领域包](../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/package-info.java)中直接依赖事务注解和持久化实现。
- **前端**：生产 TS/TSX 的静态文件导入图含类型时有 5 组环，按项目 TypeScript 选项转译、只计保留的静态导入时是 0 组。例如[面板控制器](../frontend/src/features/thread/runtime/controllers/useBoundThreadPanelViews.tsx)从 Pane 导入的是类型，不构成浏览器初始化循环。[普通 PR](../.github/workflows/docker-publish.yml)会编译前端，但默认不执行 ESLint；构建成功不能替代分层规则检查。

库表中的所有权、使用资格和执行身份是另一组边界，见 [Schema：账号关联](modules/schema.md#账号关联与资源归属)与 [Workspace 成员权限](workspace-membership.md#管理权与内容访问权)。
