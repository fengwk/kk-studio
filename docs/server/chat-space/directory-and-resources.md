# 目录树与资源管理

ChatSpace 把协作空间里的文件夹分组（`Group`）以及两类内容资源——Agent 对话会话（`Session`）与画布（`CanvasDocument`）——统一组织成一棵带版本号的目录树。所有目录写操作均通过 `expectedTreeVersion` 执行乐观锁校验（CAS）并递增空间的 `tree_version`。

## 目录树结构、排序与防环

目录服务独占分组与内容项的组织结构，不耦合底层会话或画布的内部执行状态：

- **同级两段排序**：同一父分组（或根目录）下，分组按 `position` 从 `0` 连续递增，内容项（会话与画布共用序列）同样从 `0` 连续递增；界面展示时始终先列分组、再列内容项。
- **延迟唯一约束**：分组与内容项的同级位置唯一约束均声明为数据库延迟校验（`DEFERRABLE INITIALLY DEFERRED`），允许在单事务内直接重排或互换顺序而不会在中途触发冲突。
- **防环与重名保护**：移动分组前持空间锁沿父链上溯，拒绝把分组移到自身或子孙目录之下；同一父分组下分组名大小写不敏感归一化唯一（天然防重，无需冗余幂等列）。
- **实时变更推送**：目录变更提交后发布 `chat_space_changed` 通知，驱动浏览器工作台按版本合并增量或刷新快照。

## Session 新建、Branch、Fork 与深删

```mermaid
---
title: 新建会话与 Fork 事务流
---
flowchart TD
  Req["HTTP 请求<br>Idempotency-Key"] --> Probe["事务外探测<br>Env READY · cwd"]
  Probe --> Lock["短事务加锁<br>账号 · 空间 · 资产"]
  Lock --> Commit["写入 Session / Thread<br>Item · tree_version"]
  Commit --> Notify["发布 chat_space_changed"]
```

| 操作 | 路由与核心行为 |
| --- | --- |
| **新建 Session** | `POST /api/chat-spaces/{spaceId}/sessions`（必填规范小写 UUID `Idempotency-Key`）：支持携带可选首轮输入原子提交，同时消费对应宿主 Temp 上传回执，并登记请求指纹与目录版本号支持精确幂等重放 |
| **新建公开分支（Branch）** | `POST /api/chat-spaces/{spaceId}/threads/{sourceId}/branches`（校验 `Idempotency-Key`）：在同一 `Session` 内基于源线程新建独立执行根 `Thread`，沿用会话已绑定的 `(environment_id, cwd)` |
| **复制会话（Fork）** | `POST /api/chat-spaces/{spaceId}/forks`（校验 `Idempotency-Key`）：后端支持跨空间与指定目标分组 `groupId`（默认根目录，纳入幂等指纹）；前端弹窗默认保持在当前空间并继承源会话所在文件夹。复制历史至指定 `turnEndEntryId` 并同事务保留正式 Blob 引用，不迁移授权、YOLO 或 Temp 附件 |
| **移动与深删** | `PUT /api/chat-spaces/{spaceId}/items/{id}/position` 调整目录中 Session 或 Canvas 的位置、不改绑定环境；`DELETE /api/chat-spaces/{spaceId}/sessions/{id}` 锁空间后委托执行内核同事务深删线程树、命令、工具调用、退出账本、Blob 引用与目录放置行 |

## Canvas 管理

- **创建画布（`POST /api/chat-spaces/{spaceId}/canvases`）**：按 `Idempotency-Key` 幂等创建底层 `CanvasDocument`，并在 `chat_space_item` 写入放置行（画布不绑定 Environment 或 `cwd`）。
- **深删画布（`DELETE /api/chat-spaces/{spaceId}/canvases/{id}`）**：同时校验目录 `expectedTreeVersion` 与画布 `expectedRevision`，在同一事务内深删画布文档、节点、资源引用与目录项。
- **画布内编辑与运行**：画布内部图编辑与函数运行走 [Canvas 规格契约](../canvas/spec.md) 定义的画布接口，访问授权按该画布所在空间的成员资格判定。

## 远端目录浏览与执行期 `space inspect`

- **宿主机目录浏览**：`POST /api/chat-spaces/{spaceId}/environments/{environmentId}/directories` 核验当前成员对目标环境的使用资格后，按请求体目录参数通过 Daemon 只读列举宿主机目录，供新建会话或 Fork 选择绝对工作目录。
- **执行期空间巡检（`kk-cli space inspect`）**：注册为平台执行期操作 `space.inspect`，校验当前执行归属与空间放置一致后，按每页 **100** 条的严格游标（`<space>:<scope>:<parentId>:<afterKind>:<afterId>`）只读分页返回本空间的分组、会话、画布与公开分支元数据，杜绝跨空间越权读取（完整参数见 [kk-cli 命令参考](../../environment/kk-cli.md#11-space--查看当前协作空间目录)）。

## 参考文档

- [ChatSpace 数据模型](data-model.md)：ChatSpace 业务表的完整字段结构、唯一索引、外键级联与下层表联动
- [Canvas 规格契约](../canvas/spec.md)：Canvas 命令与冲突枚举、Function 限额、HTTP 路由与持久化表字段
- [kk-cli 命令参考](../../environment/kk-cli.md)：Environment Daemon 唯一可执行文件的运维与执行期命令参考

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
