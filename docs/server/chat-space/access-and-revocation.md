# 访问准入与事件撤权

如果同事在你选择工作目录后撤回了共享，提交时会重新检查使用权。若回合已获准运行，撤权事务先提交，随后由执行模块查找受影响的任务并停止失权运行。浏览器收到的通知只提示权限可能变化，不能代替这两次检查。

## 事前准入与固定锁序

平台的准入服务 [SpaceAccess](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/SpaceAccess.java) 负责判断能否操作。它通过 `SpaceRelations` 查询成员、共享与会话位置，由 ChatSpace 实现查询。这样，平台不必直接依赖空间业务代码。

### 资格判定规则

- **成员与防探测**：要求操作人账号启用且属于目标空间成员；非成员统一返回 **`404 RESOURCE_NOT_FOUND`**，不泄露空间是否存在。
- **已归档空间边界**：针对已归档空间的新写入（新建会话、Fork 目标、提交回合）统一返回 **`409 SPACE_ARCHIVED`**；只读查看、向活跃空间 Fork 以及停止已在途运行仍正常放行。
- **资产与内部子代理资格**：使用 `Environment` / `Agent` 要求操作人启用、资产未删且资产所有者启用；若资产归本人则按自有（`OWNED`）放行，否则需存在本空间有效共享记录（`SHARED`）。内部子代理须逐条核对父子同属启用所有者且委派边仍存在；这与公开分支间的跨会话派发不同。
- **会话放置与回合资格**：放置行绑定执行环境；`EXISTING` 的会话共享 `cwd`，`MANAGED` 的放置行不存共享 `cwd`，按公开分支解析实际目录。回合资格检查返回环境和实际目录，即使 Agent 未绑定环境。普通放置查询隐藏垃圾箱，不能凭已知 ID 继续访问或执行；垃圾箱作为单独资源仅向空间 `OWNER` 开放。只读预检不能代替提交时的锁内复核。

### 准入时的加锁顺序

回合接纳、Fork、新建会话、Temp 归档与定时任务提交按需锁定以下对象。统一顺序减少并发操作相互等待的风险。跨空间 Fork 同时检查两处成员资格，但只要求目标空间可写：

```text
1. 参与账号（操作人与资产所有者，数字 ID 升序） → studio_user FOR SHARE，缺失或停用则拒绝
2. 参与空间（Fork 时含源与目标，数字 ID 升序）  → chat_space + chat_space_member
3. 资产行（Environment / Agent，按类型与数字 ID 升序） → environment / agent FOR SHARE
4. 子代理委派边（按 parentId + subagentId 升序） → agent_subagent FOR SHARE
5. 共享关系行（仅 SHARED 来源） → chat_space_environment / chat_space_agent FOR SHARE
6. 目录放置行（Fork 源 / 定时任务 / 归档） → chat_space_session
7. 执行内核锁阶梯（由 Harness 存储层独立守护）
8. 上传行，再到 Blob 行（各自按 ID 升序一次锁定） → storage_upload → storage_blob
```

目录检查、规则准备和临时附件（Temp）传输在数据库事务外完成。提交时在短事务内重新核对资格与相关版本。若加锁后发现资产所有者与准备加锁时不同，返回 `409 ASSET_OWNER_CHANGED`，可重新发起请求。

提交与取消共享并发时，工作台上的选择还有效吗？对借用者来说，结果取决于提交锁内复核时共享是否仍存在。

```mermaid
---
title: 撤回时序
---
sequenceDiagram
  participant T as 回合提交
  participant S as 空间数据库
  participant R as 取消共享
  T->>S: 锁定空间与共享并核验
  R->>S: 请求空间写锁，等待
  T->>S: 接纳回合并提交
  S-->>R: 获得空间写锁
  R->>S: 删除共享并提交
```

图中回合已经获准，[撤权处理](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceRevocations.java)会触发执行期复核。反过来，若撤回先完成，提交时找不到共享记录，不能沿用预检结果。锁等待与已排队回合的停止分别见[空间并发测试](../../../server/apps/chat-space/src/test/java/fun/fengwk/kkstudio/chatspace/ChatSpacePostgresIntegrationTest.java)。

## 执行期 CLI 与公开分支委派

执行期命令走当前 Daemon 环境卡所属的 Studio 部署，数字 ID 按该部署解释，不用来跨部署查找资源。Server 用来源环境、执行 ID、控制 ID 与实际工作目录核验活动执行，再以该执行的真实用户检查业务权限。共享 Agent 不会把所有者的权限交给使用者；子代理不能借 CLI 越过当前空间与操作各自的授权。目录、定时任务及工作区操作沿用各自的成员、所有者和目标检查；审批也不能用来给自己的工具请求自批。业务拒绝不能改走 Shell 来绕过授权或业务确认。

目录与定时任务写入前先核验来源执行。等待业务锁期间，来源可能已结束或失权，因此在写事务提交前用独立的可重复读快照再核对一次已提交的执行和授权事实。复核失败时回滚本次写入，不向调用方报告成功。合并和重建在目标锁内同样以独立快照核验来源执行；宿主操作已发出时，复核失败不能证明宿主未执行。

公开分支间的 `thread.send`、`thread.branch` 要求源为活动的公开执行根，源 Agent 属于当前启用用户，且该 Agent 明确启用 `allow_delegation`（默认关闭，不是空间开关）。目标必须处于同一空间，不能给源分支自身发送；允许以源分支为素材新开一个公开分支。已经接受委派的目标控制不能再向外派发。每个源控制最多接受 8 次派发；已有 4 个不同的目标控制仍忙时，拒绝新的派发。

宿主准备前先检查来源、目标与限额，接纳时在业务锁内按实际目标分支复核。派发记录与目标命令同事务写入；以源控制和 UUID 请求键去重。重放必须匹配原请求、来源及操作者并重新获得当前资格，只返回原派发回执，不多记配额或再次提交。

## 权限变更与在途任务

账号或资产变更不跨模块锁定空间。撤权事件提交后，相关监听器按优先级把处理放入本机队列，由专用线程依次执行短事务。发布方不等待清理或停止完成。通知仅加速停止。Harness 在模型规划与发起、工具执行、Local 启动和委派准入时复核原有依赖，并定期扫描活跃执行。

**为什么重新共享也救不回旧回合？** 成员、共享和委派关系重建时会分配新的授权序号（`authorization_epoch`）。即使账号和资产 ID 完全相同，新关系也不能替代运行获准时的关系。仅修改成员角色不会重建成员关系。

| 触发源 | 源域短事务写入 | 领域事件与提交后清理 |
| --- | --- | --- |
| **账号停用 / 恢复** | 锁并更新账号状态（停用时更新授权代次并删除该账号的登录会话，恢复时写入 `reenabled_at`） | Environment 独立订阅账号停用通知并复核连接。停用发 `UserDisabled` → `@Order(20)` ChatSpace 通知刷新访问（保留定时任务和成员/共享行） → `@Order(40)` Harness 按相关账号状态和授权代次复核，仅停止失权的回合；恢复发 `PlatformAccountEnabledEvent` → ChatSpace 仅通知相关空间刷新（`chat_space_changed`）；两类账号事件均不修改闹钟 |
| **空间归档 / 取消归档** | 更新 `chat_space.archived_at` 与版本，取消归档时记录 `unarchived_at` | 归档限制新增内容和执行，不撤销成员资格；仍可停止已有运行。定时任务到期时独立复核空间状态 |
| **Environment 删除** | 离线校验 + 物理删或软删清凭据 | 发 `AssetUnavailable(ENVIRONMENT)` → `@Order(20)` 删空间共享并关闭关联定时任务（`enabled=false`） → `@Order(40)` Harness 停回合与远端执行 |
| **Agent 删除** | 入向子代理校验 + 物理删或软删清关联 | 发 `AssetUnavailable(AGENT)` → `@Order(20)` 删空间共享并关闭关联定时任务（`enabled=false`） → `@Order(40)` Harness 停回合 |
| **移除子代理委派边** | 更新 `agent_subagent` | 发 `AgentDelegationRemoved` → `@Order(20)` 广播空间失效 → `@Order(40)` Harness 停依赖该边的运行 |
| **移出成员 / 取消共享** | 锁单一 `chat_space`，删成员或共享边并关闭受影响定时任务 | 发 `ScopeAccessChanged` → `@Order(40)` Harness 停本空间失权回合、未应用命令与跨环境执行 |

停用定时任务会移除对应的调度记录，保留定义和提交记录。即使重新取得使用资格，也要由定时任务创建者手动启用。

**资产删除已提交，但节点在清理前退出怎么办？** 开启 `kk-studio.harness.runtime.workers-enabled` 的节点启动一分钟后开始[核对资产依赖](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceAssetReconciliation.java)，每次结束后间隔一分钟再查。按 ID 分别取共享 Agent、共享环境、启用定时任务各最多 128 项，各自到末页后从头再查。续聊和分支定时任务检查会话绑定的环境。发现已软删除的资产时，逐个在短事务内删除残留共享、关闭相关定时任务并删除闹钟。其他节点已清理的无需再写；仅停用账号不会触发这种清理。完成一轮可能需要多次扫描。

## 实时失效通知

新增成员、建立共享或切换归档状态时，ChatSpace 还会发出 `SharingChanged`。平台提交后据此安排成员环境的技能刷新。移出成员或撤回共享则通过 `ScopeAccessChanged` 触发刷新。两者都不同于下面用于提示重新读取状态的通知。

- **`chat_space_access`**：撤权提交后经 `NotificationBus` 广播（载荷标明触发源，如 `disabled:<userId>`、`delete:environment:<id>`、`<spaceId>:member:<userId>`），提示中继授权服务复核、浏览器刷新访问状态。
- **`chat_space_changed`**：目录、成员、共享与定时任务变动后以 `<spaceId>` 广播，驱动工作台更新。目录投影失去基线时重新订阅或通过 HTTP 取完整目录，不把提示当成顺序日志。
- **`chat_space_trash_changed`**：移入垃圾箱、恢复或永久删除后提示空间 `OWNER` 刷新垃圾箱；收到提示不代表仍有资格，订阅与提取列表均检查当前角色。

## 参考文档

- [ChatSpace 数据模型](data-model.md)：ChatSpace 业务表的完整字段结构、唯一索引、外键级联与下层表联动

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
