# 访问准入与事件撤权

如果同事在你选择工作目录后撤回了共享，提交时会重新检查使用权。若回合已获准运行，撤权事务先提交，随后由执行模块查找受影响的任务并停止失权运行。浏览器收到的通知只提示权限可能变化，不能代替这两次检查。

## 事前准入与固定锁序

平台的准入服务 `SpaceAccess` 负责判断能否操作。它通过 `SpaceRelations` 查询成员、共享与会话位置，由 ChatSpace 实现查询。这样，平台不必直接依赖空间业务代码。

### 资格判定规则

- **成员与防探测**：要求操作人账号启用且属于目标空间成员；非成员统一返回 **`404 RESOURCE_NOT_FOUND`**，不泄露空间是否存在。
- **已归档空间边界**：针对已归档空间的新写入（新建会话、Fork 目标、提交回合）统一返回 **`409 SPACE_ARCHIVED`**；只读查看、向活跃空间 Fork 以及停止已在途运行仍正常放行。
- **资产与委派资格**：使用 `Environment` / `Agent` 要求操作人启用、资产未删且资产所有者启用；若资产归本人则按自有（`OWNED`）放行，否则需存在本空间有效共享记录（`SHARED`）。使用带子代理的 Agent 时逐条核对父子同属启用所有者且委派边仍存在。
- **会话放置与回合资格**：已放置的会话始终有执行环境和工作目录。回合资格检查成功时返回两者，即使 Agent 本身未绑定环境。找不到会话放置时按资源不存在处理；只读资格检查发现 Agent 或环境不可用时不返回资格，提交回合时仍按固定锁序重新校验。

### 准入时的加锁顺序

回合接纳、Fork、新建会话、Temp 归档与排期提交按需锁定以下对象。统一顺序减少并发操作相互等待的风险。跨空间 Fork 同时检查两处成员资格，但只要求目标空间可写：

```text
1. 参与账号（操作人与资产所有者，UUID 升序） → studio_user FOR SHARE，缺失或停用则拒绝
2. 参与空间（Fork 时含源与目标，UUID 升序）  → chat_space + chat_space_member
3. 资产行（Environment / Agent，按类型与 UUID 升序） → environment / agent FOR SHARE
4. 子代理委派边（按 parentId + subagentId 升序） → agent_subagent FOR SHARE
5. 共享关系行（仅 SHARED 来源） → chat_space_environment / chat_space_agent FOR SHARE
6. 目录放置行（Fork 源 / 排期 / 归档） → chat_space_session
7. 执行内核锁阶梯（由 Harness 存储层独立守护）
8. 上传行，再到 Blob 行（各自按 ID 升序一次锁定） → storage_upload → storage_blob
```

目录检查、规则准备和临时附件（Temp）传输在数据库事务外完成。提交时在短事务内重新核对资格与相关版本。若加锁后发现资产所有者与准备加锁时不同，返回 `409 ASSET_OWNER_CHANGED`，可重新发起请求。

例如提交与取消共享并发时，若提交先锁住共享记录，撤回要等提交事务结束，再处理已获准的运行；若撤回先完成，提交找不到共享记录，不能沿用之前的查询结果。

## 权限变更与在途任务

账号或资产变更不跨模块锁定空间。撤权事件提交后，相关监听器按优先级把处理放入本机队列，由专用线程依次执行短事务。发布方不等待清理或停止完成。通知仅加速停止。Harness 在模型规划与发起、工具执行、Local 启动和委派准入时复核原有依赖，并定期扫描活跃执行。

**为什么重新共享也救不回旧回合？** 成员、共享和委派关系重建时会分配新的授权序号（`authorization_epoch`）。即使账号和资产 ID 完全相同，新关系也不能替代运行获准时的关系。仅修改成员角色不会重建成员关系。

| 触发源 | 源域短事务写入 | 领域事件与提交后清理 |
| --- | --- | --- |
| **账号停用 / 恢复** | 锁并更新账号状态（停用时更新授权代次并删除该账号的登录会话，恢复时写入 `reenabled_at`） | Environment 独立订阅账号停用通知并复核连接。停用发 `UserDisabled` → `@Order(20)` ChatSpace 通知刷新访问（保留排期和成员/共享行） → `@Order(40)` Harness 按相关账号状态和授权代次复核，仅停止失权的回合；恢复发 `PlatformAccountEnabledEvent` → ChatSpace 仅通知相关空间刷新（`chat_space_changed`）；两类账号事件均不修改闹钟 |
| **空间归档 / 取消归档** | 更新 `chat_space.archived_at` 与版本，取消归档时记录 `unarchived_at` | 归档限制新增内容和执行，不撤销成员资格；仍可停止已有运行。排期到期时独立复核空间状态 |
| **Environment 删除** | 离线校验 + 物理删或软删清凭据 | 发 `AssetUnavailable(ENVIRONMENT)` → `@Order(20)` 删空间共享并关闭关联排期（`enabled=false`） → `@Order(40)` Harness 停回合与远端执行 |
| **Agent 删除** | 入向子代理校验 + 物理删或软删清关联 | 发 `AssetUnavailable(AGENT)` → `@Order(20)` 删空间共享并关闭关联排期（`enabled=false`） → `@Order(40)` Harness 停回合 |
| **移除子代理委派边** | 更新 `agent_subagent` | 发 `AgentDelegationRemoved` → `@Order(20)` 广播空间失效 → `@Order(40)` Harness 停依赖该边的运行 |
| **移出成员 / 取消共享** | 锁单一 `chat_space`，删成员或共享边并关闭受影响排期 | 发 `ScopeAccessChanged` → `@Order(40)` Harness 停本空间失权回合、未应用命令与跨环境执行 |

关闭排期会删除对应的定时任务，保留定义和提交记录。即使重新取得使用资格，也要由排期创建者手动启用。

## 实时失效通知

新增成员、建立共享或切换归档状态时，ChatSpace 还会发出 `SharingChanged`。平台提交后据此安排成员环境的技能刷新。移出成员或撤回共享则通过 `ScopeAccessChanged` 触发刷新。两者都不同于下面用于提示重新读取状态的通知。

- **`chat_space_access`**：撤权提交后经 `NotificationBus` 广播（载荷标明触发源，如 `disabled:<userId>`、`delete:environment:<id>`、`<spaceId>:member:<userId>`），提示中继授权服务复核、浏览器刷新访问状态。
- **`chat_space_changed`**：目录、成员、共享与排期变动后以 `<spaceId>` 广播，驱动前端目录树刷新；断线或遇缺口时经 HTTP 全量回读恢复。

## 参考文档

- [ChatSpace 数据模型](data-model.md)：ChatSpace 业务表的完整字段结构、唯一索引、外键级联与下层表联动

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
