# 工作区持久化

模块分层见[系统设计](../system-design.md)。

[`apps/workspace`](../../apps/workspace/pom.xml) 管理共享空间的配置、成员、目录、资源放置和定时任务。管理员通过 `/api/admin/workspaces` 管理空间与成员；工作台通过 `GET /api/workspaces` 只列出本人被分配的空间，成员在 `/api/workspaces/{workspaceId}/…` 下使用空间。管理员不因角色获得正文访问权。管理页的成员关系来自 Workspace，账号摘要由账号服务批量提供。归档只改变列表分组，不撤销成员或停止任务。

Workspace 实现平台定义的 `ResourceOwnership` 查询端口，按 Session 或 Canvas 批量解析空间，并判断当前用户是否是该空间成员；未放置与已放置但非成员是不同结果。Thread 的执行根与 Session 由 Harness 解析；`ResourceAccess` 在平台统一使用这些事实鉴权。业务写在事务内先锁账号并复验启用状态，再锁成员行；结构写在两者之间锁空间，最后才取领域锁。

配置版本与目录版本独立。目录结构写在空间行锁内重排同级顺序、推进树版本；只改空间名称不改树版本。创建会话、复制会话和创建画布时，领域对象与放置边在同一事务落库。归属边不复制领域标题；目录树在同一只读 `REPEATABLE READ` 快照中读取目录、标题和执行状态。

定时任务保存规则和自动执行账号；下一次待处理时间只由对应的 SCHEDULE Work 提供。移除成员在同一事务暂停该账号在本空间的启用任务并撤销其 Work，保留规则和历史。任一成员可以用本人身份立即运行，使用 `Idempotency-Key` 去重，不改变自动排期。接口与失败反馈见[工作区交互](../workspace-interactions.md#定时任务)。
