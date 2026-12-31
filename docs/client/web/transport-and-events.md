# 传输、契约与事件通道

打开工作台后，浏览器用 HTTP 提交修改、按游标续读历史，用 `/ws/client` 订阅快照和变化。传临时附件或操作 IDE 终端时，浏览器还会与执行环境建立加密会话。这里的多路复用（Mux）是指一条连接可以同时传多条独立的逻辑流。

```mermaid
---
title: 通信路径
---
flowchart TD
  Feat["业务页面"] --> Http["HTTP 请求器"]
  Feat --> Evt["事件订阅"]
  Feat --> Mux["加密数据流<br>中继或直连"]
  Http --> Srv["Studio Server"]
  Evt --> Srv
  Mux --> Env["Environment Daemon"]
```

箭头指向处理请求或数据的端点。即使数据已直连，浏览器仍通过 Server 获取授权、交换信令。

## HTTP 请求器、生成契约与服务归属

- **统一请求封装**：[`shared/api/client.ts`](../../../client/web/src/shared/api/client.ts) 统一处理请求超时（默认 **60 秒**）、`Accept-Language` 语言头与幂等键，并把服务端 RFC 9457 错误响应转为结构化 `ApiError{status, code, reason, detail, errors}`；收到 `401 NOT_AUTHENTICATED` 时自动弹出锁屏重登。
- **成功响应**：要求数据的路由收到空正文、JSON `null`、204 或 205 时报告 `empty_response`。空数组是有效列表，文本和文件允许零字节。无正文路由按生成契约处理；例如删除工作台标签成功返回 204。
- **请求失败**：超时会中止浏览器请求并报告 `timeout`，不代表 Server 一定没有提交。共享的拒绝判定把 `401`、`408`、`429` 以外的 4xx 认作明确拒绝。对结果未知的写入，由业务页面决定如何核对或用原幂等键重试，不由请求器自动重发。
- **生成契约**：改 HTTP 路由或数据传输对象（DTO）时，沿 [TypeScript 契约生成器](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/generated/TsContractGenerator.java)查服务端定义；二进制消息查 [Protobuf 源文件](../../../server/platform/daemon-server/src/main/protocol)。用[生成脚本](../../../scripts/dev/verify/generated-contracts/write.sh)更新客户端，不直接修改 `contracts.ts` 或生成的协议模块。
- **平台与业务服务分层**：[`shared/api/`](../../../client/web/src/shared/api) 只放平台通用服务（Agent、Harness、交互、任务、资源读写、技能库、系统上下文与会话过期）。空间、环境、IDE、配置同步与系统设置请求各自留在所属 Feature。时间格式化、IndexedDB 与错误文案映射集中在 [`shared/lib/`](../../../client/web/src/shared/lib)。

## 单连接事件通道（`/ws/client`）

用户登录后，[`platform/app-events/`](../../../client/web/src/platform/app-events) 建立一条多路复用连接（Mux 层不另加密，HTTPS 部署使用 WSS） `/ws/client?build=<version>`，打开优先级 1 的 `events` 流（4 字节大端长度定界 JSON 帧），按需在同连接打开 `relay` 流：

- **连接状态与重连退避**：状态覆盖 `idle | connecting | ready | backoff | stopped`。握手超时 **15 秒**，连续错过 **3 次**服务端心跳判定失联。退避序列为 `[250, 500, 1000, 2000, 5000, 10000] ms`（叠加 `+0%..+20%` 随机正向抖动），收到 `connected`、网络恢复或页面切回可见时重置退避。
- **确定性关闭处理**：
  - `1012`（服务重启）：以 `0 ms` 定时器立即重连，不计入退避；
  - `4000`（`reason = STUDIO_VERSION_CHANGED`）：停止重连并提示刷新页面加载新版本；
  - `4001`：触发锁屏重登；
  - `1002` / `1008`：协议或策略错误，停止自动重连。

### 多窗格如何共享订阅

同一资源只向 Server 订阅一次。第一个使用者先登记监听器再发起订阅，最后一个使用者离开才取消。因此关闭一个分支窗格不会让另一格中的同一分支停止更新。

- **指定资源**：`thread`、`thread-tree`、`space` 和 `space-tree` 按类型与规范的正 int64 十进制字符串区分。UUID 用于目录订阅身份及 IDE 视图、绑定申请等非业务身份，不用作业务资源编号。
- **全局提示**：`actor-threads`、`interactions`、`environments` 和 `spaces` 通知列表变化，由使用者重新读取数据。`workbench-tabs`、`assets`、`schedules` 同样不带资源 ID，`changed` 只作空提示。工作台分别重读标签列表、使账号和各空间缓存中的资产查询失效、使本人的定时任务查询失效。通知不携带布局补丁或新的授权，见[事件解析测试](../../../client/web/src/platform/app-events/__tests__/protocol.test.ts)。

### 出错时影响哪些窗格

| 收到的消息 | 浏览器处理 |
| --- | --- |
| 无法定位资源的坏帧 | 终止连接，不再自动重连 |
| 能定位资源但载荷非法 | 只向该资源报告 `INVALID_EVENT_PAYLOAD`；对话分支请求恢复快照 |
| 合法的 `error` 帧未指定资源 | 拒绝等待确认的 IDE 使用请求，由调用方决定下一步；15 秒内没有收到确认时同样处理 |
| `RESOURCE_NOT_SUBSCRIBED` | 清除该资源的订阅游标；对话分支重新订阅 |
| `RESOURCE_NOT_FOUND` | 分支标为不可用，暂停订阅并取消在途读取；空间目录遇此错误则触发成员资格复核 |

## 首次打开与断线恢复

重连后，事件管理器重新订阅仍在使用的资源。订阅确认只说明 Server 已接受订阅，窗格还要按资源核对本地数据：

| 资源 | 内容加载方式 |
| --- | --- |
| 空间目录 | 每次订阅使用新的 `subscriptionId`，不发送目录版本或游标。基线失败可手动重试订阅 |
| 对话分支与执行树 | 分支用 `afterEntryId` 指明已读位置，分支与执行树都可在事件流上请求刷新快照。执行树用 `afterTreeCursor` 衔接增量，该游标不适用于空间目录 |
| 托管 IDE | 同一页面断线时核对视图身份与使用意图，不重放已登记的开窗请求；从工作台布局重新创建窗格则登记新视图 |

对话分支的快照、执行树和空间目录的快照或增量超过单帧预算时，Server 只发 `snapshot-ref`，浏览器再通过 HTTP 读取正文。分支通知带 `version` 供判断快照新旧，并带投影指纹 `fingerprint`；同一订阅只按指纹去重（不同投影指纹不同，即使 `version` 相同也会回读），显式 `refresh` 或收到完整分支快照后清除去重记录。两种树不带这两个字段。执行树显式刷新失败时解除恢复标记，保留原树并允许手动重试。帧格式和游标约束见[客户端事件规格](../../server/web/client-events-spec.md)。

生成快照失败时只返回资源级错误 `THREAD_SNAPSHOT_FAILED` 或 `TREE_SNAPSHOT_FAILED`，不终止连接。其他资源的订阅可以继续。

### 为什么目录有时不发 HTTP 请求

`spaces` 提示复核成员空间列表（`GET /api/spaces`）。单个 `space` 的 `changed` 使该空间下的元数据查询失效，不重读目录。[目录同步](../../../client/web/src/features/space/useSpaceRealtime.ts)单独订阅 `space-tree`，收到 `snapshot-ref` 才转用 `GET /api/spaces/{spaceId}/tree`。

```mermaid
---
title: 目录同步
---
flowchart TD
  A["等待新订阅基线"] -->|完整快照| B["缓存目录"]
  B -->|同订阅增量| C["按编号移除、更新"]
  C --> B
  A -->|回读提示| D["HTTP 读取全量"]
  B -->|回读提示| D
  D --> E["替换目录，不合并增量"]
```

进入 HTTP 模式后忽略增量。读取期间再收到提示就不采用该次响应，多次提示合并为一次后续读取。`resync` 或非 HTTP 模式下增量缺少基线时重新订阅。断线、重订阅或组件卸载时废弃旧读取，迟到结果不能覆盖新目录。

资产授权会影响目录中的分支比较入口。首次连接和重连时，浏览器先订阅 `assets`，再订阅 `space-tree`。服务端确认资产订阅后立即发送的首条 `changed` 由随后到达的目录基线覆盖，不重复订阅。后续 `assets` 的 `changed` 或 `resync` 会让已挂载的目录重新订阅，以新的 `canCompare` 为准。

复用已有资产订阅时，浏览器只重放订阅确认，不重放首条提示。此时即使新目录仍在等待基线，也不能跳过下一条资产变化。放弃借用后，[共享弹窗](../../../client/web/src/platform/DirectSharing.tsx)还会主动使账号和各空间对应的资产列表失效。放弃环境也会刷新 Agent 列表，因为本地 Agent 可能绑定了该环境。

回读目录收到 `401 NOT_AUTHENTICATED` 时清除旧树，同账号重新登录后，等成员资格复核通过再展示新快照。`403`、`404` 等访问被拒的响应按目录失权处理。可用[重新登录回归测试](../../../client/web/src/app/App.test.tsx)核对两次登录之间显示的内容。

换空间不一定取消订阅：[工作台](../../../client/web/src/features/space/SpaceShell.tsx)还为已挂载窗格绑定的可见空间维护各自的目录。对照[目录同步测试](../../../client/web/src/features/space/useSpaceRealtime.test.tsx)检查乱序响应和重复提示。

## 端到端 Mux 与临时文件传输

[`client/web/src/platform/mux/`](../../../client/web/src/platform/mux) 负责浏览器与宿主机 Environment 之间的端到端加密传输与临时文件协议，[`platform/app-events/temp-attachments.ts`](../../../client/web/src/platform/app-events/temp-attachments.ts) 组合授权信令与直传连接：

1. **按需申请授权**：浏览器先经 `events` 流发送 `file-grant`，换取绑定标签页内存临时公钥的目标连接授权。
2. **先中继，再尝试直连**：每对端点复用同一条端到端 Noise IK + Mux 会话，先由 Server 中继。允许直连时，后台交换信令尝试切换到 WebRTC P2P；直连断开后回退中继。切换的只有数据，授权、信令和订阅仍经过 Server。
3. **文件校验与传输路线**：上传和读取时由 [`tempFile.ts`](../../../client/web/src/platform/mux/tempFile.ts) 分块计算整个文件的 SHA-256 摘要，而不是逐块比较摘要。临时传输用 UUID 标识操作，服务端上传回执是规范的正十进制字符串。环境侧栏与 IDE 窗格标题栏实时展示当前路线（`Idle / Connecting / Relay / P2P`）。

## 测试入口

- **断线与坏帧**：先看[连接测试](../../../client/web/src/platform/app-events/__tests__/connection.test.ts)的关闭码与退避，再看[订阅管理测试](../../../client/web/src/platform/app-events/__tests__/manager.test.ts)的资源分发。
- **Vitest + jsdom 单测**：由 [`test-setup.ts`](../../../client/web/src/test-setup.ts) 统一清理本地存储、固定中文语言并模拟几何与媒体 API。
- **Playwright 浏览器测试**：位于 [`client/web/browser-tests/`](../../../client/web/browser-tests)，由 [`playwright.config.ts`](../../../client/web/playwright.config.ts) 驱动。

## 系统上下文段落

快照及事件中的 SYSTEM `payload.sections` 只包含 `{name, bytes}`，大小按正文 UTF-8 编码计算，对所有者同样不预取正文；基线标识、段落移除与工具增删仍保留。正文按需请求 `GET /api/harness/sessions/{sessionId}/entries/{entryId}/system/{section}`，成功返回 `{text}`。

能读会话不等于能读全部段落。Server 按该回合保存的身份核对权限：角色说明看 Agent 所有者，技能和主机规则看环境所有者，协作说明等看发起人。具体分类见[平台规格](../../server/platform/l3-harness-platform-spec.md#system-段落读取)。

- `403`：无权读取或无法确定所有者。界面显示无权查看，不提供重试。
- `404`：会话、历史记录或保存的段落不可读取。与其他非 `403` 错误一样显示失败，可重试同一接口，不通过调试接口绕过授权。

## 参考文档

- [连接与能力架构](../../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Client Web](README.md) · [系统设计](../../system-design.md)
