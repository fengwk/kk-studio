# 访问准入与事件撤权

如果同事在你选择工作目录后撤回了共享，提交时会重新检查使用权。若回合已获准运行，撤权事务先提交，随后由执行模块查找受影响的任务并停止失权运行。浏览器收到的通知只提示权限可能变化，不能代替这两次检查。

## 事前准入与固定锁序

平台的准入服务 [SpaceAccess](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/SpaceAccess.java) 负责判断能否操作。它通过 `SpaceRelations` 查询成员与会话位置，由 Studio 实现查询；资产直授由 Platform 查询。这样，平台不必直接依赖空间业务代码。

### 资格判定规则

- **成员与防探测**：要求操作人账号启用且属于目标空间成员；非成员统一返回 **`404 RESOURCE_NOT_FOUND`**，不泄露空间是否存在。
- **资产与内部子代理资格**：使用 `Environment` / `Agent` 要求操作人启用、资产未删且资产所有者启用；若资产归本人则按自有（`OWNED`）放行，否则需存在授予操作人本人的有效直授记录（`SHARED`）。内部子代理须逐条核对父子同属启用所有者且委派边仍存在；这与公开分支间的跨会话派发不同。
- **会话放置与回合资格**：放置行绑定执行环境；`EXISTING` 的会话共享 `cwd`，`MANAGED` 的放置行不存共享 `cwd`，按公开分支解析实际目录。回合资格检查返回环境和实际目录，即使 Agent 未绑定环境。只读预检不能代替提交时的锁内复核。

### 准入时的加锁顺序

回合接纳、Fork、新建会话、Temp 归档与定时任务提交按需锁定以下对象。统一顺序减少并发操作相互等待的风险。跨空间 Fork 同时检查两处成员资格：

```text
1. 参与账号（操作人与资产所有者，数字 ID 升序） → user_account FOR SHARE，缺失或停用则拒绝
2. 参与空间（Fork 时含源与目标，数字 ID 升序）  → space + space_member（空间按操作取共享锁或排他锁，成员行取共享锁）
3. 资产行（Environment / Agent，按类型与数字 ID 升序） → environment / agent FOR SHARE
4. 子代理委派边（按 parentId + subagentId 升序） → agent_subagent FOR SHARE
5. 共享关系行（仅 SHARED 来源） → environment_share / agent_share FOR SHARE
6. 目录放置行（Fork 源 / 定时任务 / 归档） → space_session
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
  participant S as 数据库
  participant R as 取消共享
  T->>S: 锁定资产与直授行并核验
  R->>S: 请求删除直授行，等待
  T->>S: 接纳回合并提交
  S-->>R: 获得行锁
  R->>S: 删除共享并提交
```

图中回合已经获准，[撤权处理](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/ChatSpaceRevocations.java)会触发执行期复核。反过来，若撤回先完成，提交时找不到共享记录，不能沿用预检结果。成员变动与提交交错见[空间并发测试](../../../server/studio/src/test/java/fun/fengwk/kkstudio/studio/ChatSpacePostgresIntegrationTest.java)。

## 执行期 CLI 与公开分支委派

执行期命令走当前 Daemon 环境卡所属的 Studio 部署，数字 ID 按该部署解释，不用来跨部署查找资源。Server 用来源环境、执行 ID、控制 ID 与实际工作目录核验活动执行，再以该执行的真实用户检查业务权限。共享 Agent 不会把所有者的权限交给使用者；子代理不能借 CLI 越过当前空间与操作各自的授权。目录、定时任务及工作区操作沿用各自的成员、所有者和目标检查；审批也不能用来给自己的工具请求自批。业务拒绝不能改走 Shell 来绕过授权或业务确认。

[命令权限表](../../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ExecutionCallOperations.java)逐项要求授权，写不包含 `READ`。发送和开分支要求 `COLLABORATE`；删除分支、文件夹、定时任务分别要求 `COLLABORATE`、`ORGANIZE`、`MANAGE_SCHEDULE` 再加 `DELETE`。权限不足的命令不展示，调用时仍校验。YOLO 不扩权。

CLI 转让或删除空间、删除文件夹、分支或定时任务、共享环境还要[本人确认](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/CliConfirmations.java)。不带凭据时只返回 `{confirmationRequired, requestId, confirmationPath}`。本人在已登录 Web 核对名称并确认，原命令附 `--confirmation UUID` 提交。请求有效期 5 分钟，锁定目标后在写事务内匹配用户、执行、操作、目标、名称及适用的版本、受领人和末分支标志，一次性消费。不匹配或过期报 `403 USER_CONFIRMATION_REQUIRED`。工作台直接操作使用各自的确认流程。

目录与定时任务写入前先核验来源执行。等待业务锁期间，来源可能已结束或失权，因此在写事务提交前用独立的可重复读快照再核对一次已提交的执行和授权事实。复核失败时回滚本次写入，不向调用方报告成功。工作区比较和重建在目标锁内同样以独立快照核验来源执行；宿主操作已发出时，复核失败不能证明宿主未执行。

公开分支间的 `thread.send`、`thread.branch` 要求源为活动的公开执行根，控制与 Agent 匹配且具备相应 CLI 权限。目标必须处于同一空间，不能给源分支自身发送；允许以源分支为素材新开一个公开分支。已经接受委派的目标控制不能再向外派发。每个源控制最多接受 8 次派发；已有 4 个不同的目标控制仍忙时，拒绝新的派发。

宿主准备前先检查来源、目标与限额，接纳时在业务锁内按实际目标分支复核。派发记录与目标命令同事务写入；以源控制和 UUID 请求键去重。重放必须匹配原请求、来源及操作者并重新获得当前资格，只返回原派发回执，不多记配额或再次提交。

## 权限变更与在途任务

账号或资产变更不跨模块锁定空间。撤权事件提交后，相关监听器按优先级把处理放入本机队列，由专用线程依次执行短事务。发布方不等待清理或停止完成。通知仅加速停止。Harness 在模型规划与发起、工具执行、Local 启动和委派准入时复核原有依赖，并定期扫描活跃执行。

**复核查的是当前授权。** 原运行关联的用户、资产、空间与委派边必须仍满足资格。撤回后又重建相同关系时，按复核当时的事实判断；迟到的事件本身不能证明仍然失权。已停止的执行不会因重新授权自动恢复。连接实例、工作租约和登录会话独立校验。

| 触发源 | 源域短事务写入 | 领域事件与提交后清理 |
| --- | --- | --- |
| **账号停用 / 恢复** | 停用时撤销登录会话，恢复写 `reenabled_at` | `UserDisabled` 触发连接与执行复核，Studio 通知刷新访问。`PlatformAccountEnabledEvent` 刷新相关空间；两者均保留成员、直授关系和闹钟 |
| **Environment / Agent 删除** | Platform 删除或软删资产 | `AssetUnavailable` 后复核已删事实，关闭依赖任务；Harness 复核运行和远端执行 |
| **撤回或放弃共享** | Platform 删除个人直授行 | `DirectShareRevoked` 后刷新受领人相关空间；仅在受领人当前不拥有资产时暂停其相关启用任务。合法个人任务不依赖借用 |
| **移除子代理委派边** | 更新 `agent_subagent` | 发 `AgentDelegationRemoved` → `@Order(20)` 广播空间失效 → `@Order(40)` Harness 停依赖该边的运行 |
| **移出成员 / 退出** | 锁单一 `space`，删除成员并关闭其指向该空间的启用任务 | `ScopeAccessChanged` 触发本空间执行、未应用命令与跨环境执行的权限复核，不删除个人直授 |

停用定时任务会移除对应的调度记录，保留定义和提交记录。即使重新取得使用资格，也要由定时任务创建者手动启用。

**资产删除已提交，但节点在清理前退出怎么办？** 开启 `kk-studio.harness.runtime.workers-enabled` 的节点启动一分钟后开始[核对资产依赖](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/ChatSpaceAssetReconciliation.java)，每次结束后间隔一分钟再查。按 ID 取启用定时任务最多 128 项，到末页后从头再查。续聊和分支定时任务检查会话绑定的环境。发现已软删除的资产时，逐个在短事务内关闭相关定时任务并删除闹钟。其他节点已清理的无需再写；仅停用账号不会触发这种清理。完成一轮可能需要多次扫描。

## 实时失效通知

直授变更由 Platform 通知。Studio 在成员移出事务中处理关联任务；账号、资产、直授和内部委派变更则由 `@Order(20)` 监听器在提交后安排复核。

- **`space_access`**：撤权提交后经 `NotificationBus` 广播（载荷标明触发源，如 `disabled:<userId>`、`delete:environment:<id>`、`<spaceId>:member:<userId>`），提示中继授权服务复核、浏览器刷新访问状态。
- **`space_changed`**：空间、目录、成员变更及相关访问刷新以 `<spaceId>` 广播。目录投影失去基线时重新订阅或通过 HTTP 取完整目录，不把提示当成顺序日志。
- **`schedules`**：以任务所有者用户 ID 提示重读个人任务，不向全体成员发送任务定义。

## 参考文档

- [Studio 数据模型](data-model.md)：Studio 业务表的完整字段结构、唯一索引、外键级联与下层表联动

---

上级：[Studio](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
