# Client Web：工作台与窗格

协作工作台采用多窗格二叉树布局，允许在同一页面同时打开多个对话、画布与托管 IDE。所有状态通过 `/ws/client` 单连接增量同步，并在切页、隐藏与断线重连期间保护用户未发送草稿和 IDE 连接。

```mermaid
---
title: 工作台窗格结构
---
flowchart TD
  Route["空间路由<br>按空间隔离缓存"] --> Shell["工作台壳层<br>侧栏 · 二叉树窗格"]
  Shell --> T["对话窗格<br>Thread"]
  Shell --> C["画布窗格<br>Canvas"]
  Shell --> V["托管 IDE 窗格<br>VS Code iframe"]
```

## 空间壳层与左侧目录树

空间壳层位于 [`client/web/src/features/chat-space`](../../../client/web/src/features/chat-space)。空间路由将对话状态与交互面板（`thread`）和空间环境面板（`environment`）作为组件传给壳层，与窗格渲染器采用同样的组装方式。

- **空间记忆与布局持久化**：记录用户最近访问空间与每空间独立的侧栏宽度（默认 **264 px**，支持 **200–480 px** 拖拽与键盘调节）。
- **无冗余冷载与增量合并**：首次加载直接通过 WebSocket `chat-space-tree` 完整快照填充缓存，不发重复 HTTP 请求；增量 `delta` 仅在游标连续时应用，大变更收到 `snapshot-ref` 后回读权威接口。
- **重命名与归档确认**：目录项统一通过弹窗重命名。遇到版本冲突时读取最新目录树并重试一次，目标已删除则提示不可用。确认归档后，空间移至「已归档」列表。
- **新建会话**：未选定的 Agent 和环境从当前可用列表取首项。手动选择或编辑工作目录后，刷新列表不会替换对应目标；目标失效时需重新选择。创建结果未知时，重试沿用原请求和幂等键。

- **计划任务**：计划面板可见时，在启用任务中最早的 `nextDueAt` 到达后稍等片刻，只重新读取当前空间的计划列表；变更通知仍走原有更新路径。若回读失败或最早时间仍已过期，间隔后再查；面板或浏览器标签页隐藏时暂停定时回读。回读不重置编辑草稿，也不刷新执行记录。

## 二叉树多窗格系统

源码位于 [`client/web/src/features/chat-space/panes`](../../../client/web/src/features/chat-space/panes)：

- **稳定渲染模型**：窗格采用 `Leaf | Split` 二叉树（最多 **8** 格，单窗格最小 **320 × 240**，1 px 分割线，按用户与空间持久化）。渲染时按排序后的 `paneId` 保持稳定 DOM 顺序，防止拆分或互换窗格导致 IDE iframe 被重载。
- **4 类窗格目标规则**：
  - **空窗格（`empty`）**：当前窗格干净且无草稿时直接挂载选中的资源，否则弹出选择器；关闭或替换含未发送草稿的窗格须二次确认。
  - **对话（`thread`）**：允许同一对话在多窗格同时打开；新建 Branch 自动在旁侧空窗格或新拆窗格打开，Fork 直接替换当前窗格。
  - **画布（`canvas`）**：同一画布跨窗格自动分配最小空闲视口槽位（`0–7`）。
  - **托管 IDE（`vscode`）**：在页内移动窗格时直接交换叶节点，保持 iframe 与底层连接存活不重载。

## 对话工作台与 Fork 弹窗

源码位于 [`client/web/src/features/thread`](../../../client/web/src/features/thread)：

- **执行态与放弃等待**：界面严格映射后端四态（`RUNNING / EXIT_PENDING / WAITING / IDLE`）与停止开关；进入 `EXIT_PENDING` 时列出所有未确认物理退出的执行项，每条按版本号显式确认「放弃等待」。
- **模型选择、YOLO 与能力降级**：
  - 自有 Builtin 可选单模型/变体或模型组。自有 Local 在展开菜单时按需请求可用模型并按 Provider 分组，提供二级思考强度选择。共享 Agent 不开放模型覆盖。
  - Builtin 对话在空闲与运行中均可直接切换 YOLO（串行 latest-wins 合并并按代次隔离）。
  - Daemon 缺少 `file` 时禁用临时附件上传，缺少 `local-agent` 时禁用 Local 发送；环境所有者原地可见一键升级按钮，共享成员见只读提示。
- **审查、问答与快捷命令**：文件写/改共用带 `lossyDecode` 警示的 diff 审查组件，Local 原生问答按四态跟踪。`/compact` 仅在空闲执行根开放，`/debug` 原地只读预演模型请求。费用累计严格十进制，缺数据以 `—` 传播不补零。
- **Fork 复制弹窗**：固定在当前空间提交，提供当前空间目录选择器（默认继承源会话文件夹）与就绪环境/目录补全。源环境离线给告警，原窗格有草稿需勾选确认，结果未知时冻结请求体与幂等键供精确重试，且不继承 YOLO。

## 画布工作台

源码位于 [`client/web/src/features/canvas`](../../../client/web/src/features/canvas)：

- **三层草稿与串行命令队列**：界面按「服务端已确认快照 + 待确认命令 + 本地编辑草稿」合成展示；草稿与待确认批按 `(用户, 画布, 槽位, 编辑会话)` 隔离存入 IndexedDB，收到确认后单事务合写。
- **跨窗格单飞与流式上传**：同一画布节点的 Function Run 跨窗格共享单飞未决状态；媒体上传采用流式 Worker SHA-256 → 预约 → 直传/去重 → 完成。

## 托管 IDE 窗格、会话续期与保活

源码位于 [`client/web/src/features/environment/ide`](../../../client/web/src/features/environment/ide)：

- **标签页恢复身份与复制防撞**：在 `sessionStorage` 保存标签页恢复 ID 与恢复记录（绝不存跳转票据或 Cookie）；启动期用 **150 ms** `BroadcastChannel` 探测复制标签页，命中复制自动生成新 ID 防止抢占原视图。
- **断线恢复不重放**：先经 `events` 流登记使用意图并持久化 `intentRevision` 再发开窗请求。跨连接断线时：尚未持久化 `intentRevision` 的操作保留原 `claimId` 重试；已持久化的一律转只读 `recover` 对账，绝不重复开窗。遇 `409 VIEW_IN_USE` 按 `500ms → 8000ms` 退避等旧连接释放，遇失权或视图销毁立即卸载 iframe。
- **Cookie 探测与自动续期**：页面可见期间每 **10 秒** `GET /__ide/session` 探测，到期前约 **5 分钟**发简单 CORS `POST` 续期 12 小时（切回标签页立即重探）。
- **React 19 `<Activity mode="hidden">` 保活与快速拒连**：切页临时隐藏时保留 DOM iframe，仅当 `MutationObserver` 确认节点真实移出 DOM 才拆桥（隐藏前设 `inert` 失焦，保持 `ide-data` 不断开）；对账期间挂快速拒连监听器，使 VS Code 重连立即失败而非卡等 15 秒超时。

## 参考文档

- [连接与能力架构](../../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商

---

上级：[Client Web](README.md) · [系统设计](../../system-design.md)
