# 访问准入与事件撤权

多人协作环境下，账号停用、成员移出、取消共享、删除环境或归档空间可能与正在进行的对话和画布任务并发发生。ChatSpace 将权限控制拆为两条简洁路径：**事前准入与固定锁序**负责防止并发越权与死锁，**提交后的资格复核与撤权**负责用最短状态路径安全停止失权任务。

## 事前准入与固定锁序

ChatSpace 实现 Platform L3 定义的只读关系 SPI，为平台准入服务提供成员、共享与资源放置事实，不让平台反向依赖产品层：

### 资格判定规则

- **成员与防探测**：要求操作人账号启用且属于目标空间成员；非成员统一返回 **`404 RESOURCE_NOT_FOUND`**，不泄露空间是否存在。
- **已归档空间边界**：针对已归档空间的新写入（新建会话/画布、Fork 目标、提交回合、编辑画布）统一返回 **`409 SPACE_ARCHIVED`**；只读查看、向活跃空间 Fork 以及停止已在途运行仍正常放行。
- **资产与委派资格**：使用 `Environment` / `Agent` 要求操作人启用、资产未删且资产所有者启用；若资产归本人则按自有（`OWNED`）放行，否则需存在本空间有效共享记录（`SHARED`）。使用带子代理的 Agent 时逐条核对父子同属启用所有者且委派边仍存在。

### 单空间写事务锁序

回合接纳、Fork、新建会话、Temp 归档与排期提交均按以下全局升序顺序获取行锁，彻底消除跨事务死锁：

```text
1. 参与账号（操作人与资产所有者，UUID 升序） → studio_user FOR SHARE，缺失或停用则拒绝
2. 参与空间（Fork 时含源与目标，UUID 升序）  → chat_space + chat_space_member
3. 资产行（Environment / Agent，按类型与 UUID 升序） → environment / agent FOR SHARE
4. 子代理委派边（按 parentId + subagentId 升序） → agent_subagent FOR SHARE
5. 共享关系行（仅 SHARED 来源） → chat_space_environment / chat_space_agent FOR SHARE
6. 目录放置行（Fork 源 / 排期 / 归档） → chat_space_item
7. 执行内核锁阶梯（由 Harness 存储层独立守护）
```

所有涉及宿主机网络探测（目录检查、规则准备、Temp 传输）的工作全部在数据库事务外完成；进入短事务拿齐上述锁后再复核资格与版本号。

## 最短状态路径与事件驱动撤权

系统禁止跨模块大事务反向锁空间。任何权限或资产变更都只锁本域对象、只写本域数据，在事务内发布 L1 领域事件。提交后，下游各层在各自独立短事务（`AFTER_COMMIT` + `REQUIRES_NEW`）中按固定优先级 `@Order(20 → 30 → 40)` 清理：

| 触发源 | 源域短事务写入 | 领域事件与提交后清理 |
| --- | --- | --- |
| **账号停用 / 恢复** | 锁并更新账号状态（停用时更新授权代次并删除该账号的登录会话，恢复时写入 `reenabled_at`） | Environment 独立订阅账号停用通知并复核连接。停用发 `UserDisabled` → `@Order(20)` ChatSpace 通知刷新访问（保留排期和成员/共享行） → `@Order(30)` Canvas、`@Order(40)` Harness 按相关账号状态和授权代次复核，仅停止失权的 Run 和回合；恢复发 `PlatformAccountEnabledEvent` → ChatSpace 通知刷新访问；两类账号事件均不修改闹钟 |
| **空间归档 / 取消归档** | 更新 `chat_space.archived_at` 与版本，取消归档时记录 `unarchived_at` | 归档期间写操作返回 `409 SPACE_ARCHIVED`，排期到期时独立复核空间状态 |
| **Environment 删除** | 离线校验 + 物理删或软删清凭据 | 发 `AssetUnavailable(ENVIRONMENT)` → `@Order(20)` 删空间共享并永久暂停关联排期（`enabled=false`） → `@Order(30)` Canvas 停 Run → `@Order(40)` Harness 停回合与远端执行 |
| **Agent 删除** | 入向子代理校验 + 物理删或软删清关联 | 发 `AssetUnavailable(AGENT)` → `@Order(20)` 删空间共享并永久暂停关联排期（`enabled=false`） → `@Order(30)` Canvas 停 Run → `@Order(40)` Harness 停回合 |
| **移除子代理委派边** | 更新 `agent_subagent` | 发 `AgentDelegationRemoved` → `@Order(20)` 广播空间失效 → `@Order(30)` Canvas / `@Order(40)` Harness 停依赖该边的运行 |
| **移出成员 / 取消共享** | 锁单一 `chat_space`，删成员或共享边并永久暂停受影响排期 | 发 `ScopeAccessChanged` → `@Order(30)` Canvas 停本空间失权 Run → `@Order(40)` Harness 停本空间失权回合、未应用命令与跨环境执行 |

## 实时失效通知

- **`chat_space_access`**：撤权提交后经 `NotificationBus` 广播（载荷标明触发源，如 `disabled:<userId>`、`delete:environment:<id>`、`<spaceId>:member:<userId>`），通知 Relay 授权与浏览器实时回收权限并刷新。
- **`chat_space_changed`**：目录、成员、共享与排期变动后以 `<spaceId>` 广播，驱动前端目录树刷新；断线或遇缺口时经 HTTP 全量回读恢复。

## 参考文档

- [ChatSpace 数据模型](data-model.md)：ChatSpace 业务表的完整字段结构、唯一索引、外键级联与下层表联动

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
