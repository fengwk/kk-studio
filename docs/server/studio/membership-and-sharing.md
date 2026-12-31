# 空间、成员与资产共享

加入协作空间（Space）后，成员能看到同一目录和历史，但不一定能继续某个会话。继续工作要求本人有权使用会话绑定的执行环境和所选 Agent。空间所有者管理成员，资产所有者单独决定借给谁，两者都不因系统 `ADMIN` 身份而获得业务特权。

## 空间生命周期与用户工作台

[空间服务](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/SpaceService.java)同步处理 `PlatformAccountCreatedEvent`，在账号创建事务中插入名为 `My Space` 的普通空间，再插入创建者的成员行。`space.owner_user_id` 指定唯一所有者，延迟外键保证提交时该用户是本空间成员。停用账号不删除成员关系，也不自动转让所有权。

用户工作台（Workbench）只列本人加入的空间，按标题、数字 ID 升序。列表可以为空，读取不创建空间。下列 HTTP 路径相对 `/api/spaces`，业务 ID 在 JSON 中用规范正十进制字符串，空间返回 `{id, title, ownerUserId, version}`。

| 方法与路径 | 权限与请求 |
| --- | --- |
| `GET` / `POST` 前缀本身 | 启用账号列出空间或传 `title` 创建空间，创建者成为所有者和成员 |
| `PATCH /{spaceId}` | 所有者传 `expectedVersion`、`title` 改名；创建和改名都去掉首尾空白，结果须为 1–256 个 Unicode 码点，不含控制字符 |
| `PUT /{spaceId}/owner` | 所有者传 `expectedVersion`、`userId` 转让给另一位启用成员。不能选自己，停用或非成员目标返回 404（`user`）；原所有者仍是成员 |
| `DELETE /{spaceId}` | 所有者在正文传 `expectedVersion` 和再次输入的 `name`，须与当前标题完全相同，否则校验失败。仅可删除空空间 |

写事务按数字 ID 升序核对参与账号，再锁空间并检查成员和所有权。改名、转让和删除均在锁内检查 `expectedVersion`（规范非负十进制字符串），不符返回 `409 version_conflict`，须刷新再确认。实际改名和转让递增空间版本，成员与目录编辑不递增。

空间仍有文件夹、会话放置或非 `ABORTED`、非 `DELETED` 的创建预约时返回 `409 SPACE_NOT_EMPTY`。其他成员与以空间根为目标的定时任务不阻止删除。同一事务先停用这些任务并解除目标引用，再清除终止和已删预约、删除空间，成员关系级联删除。

## 跨空间恢复分窗

标签属于账号，不属于当前选中的空间。比如左窗打开空间 A 的分支，右窗打开空间 B 的分支，退出 B 后，标签布局仍在，但不能再凭右窗保存的 `threadId` 读取 B 的历史。

- `GET /api/workbench/tabs` 按顺序返回本人标签。写入时校验布局和绑定格式，不把引用当作访问凭证。移动或关闭标签会改变其他标签的位置和版本；收到 `workbench-tabs` 的 `changed` 通知或遇到版本冲突时，重读列表。字段、限额与版本规则见[标签接口规格](../web/http-boundary-spec.md#用户工作台标签)。
- `GET /api/workbench/threads/{threadId}` [按分支定位](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/workbench/WorkbenchThreads.java)，不要求先选空间。只有当前可见的公开根返回 `{spaceId, sessionId}`，内部线程、已删除或不可见的分支均返回 404，见[定位测试](../../../server/studio/src/test/java/fun/fengwk/kkstudio/studio/workbench/WorkbenchThreadsTest.java)。

## 成员与停用账号规则

以下路径相对 `/api/spaces/{spaceId}`。非成员返回 `404 RESOURCE_NOT_FOUND`；成员越权管理返回 `403 SPACE_OWNER_REQUIRED`。成员行没有角色字段。

| 方法与路径 | 权限与边界 |
| --- | --- |
| `GET /members` | 成员可查，按用户 ID 升序返回用户 ID 和用户名，包括停用成员 |
| `GET /user-directory` | 成员可查全部启用账号，包含已有成员 |
| `PUT /members/{userId}` | 仅所有者可直接加入启用账号，无需对方确认；不可用目标返回 404（`user`），重复加入不写入 |
| `DELETE /members/{userId}` | 所有者可移出他人，包括停用成员；找不到成员返回 404。成员也可用本人路径退出 |
| `DELETE /membership` | 本人退出。所有者通过任一路径退出均返回 `409 OWNER_TRANSFER_REQUIRED`，须先转让 |

移出或退出时，删除成员关系并在同一事务关闭该成员指向本空间的启用定时任务、删除相应闹钟。`ScopeAccessChanged` 触发提交后的执行资格复核。个人直授关系不变，退出不会撤销其他空间的使用权。

## 资产共享与脱敏投影

[Platform 直授服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/DirectShareService.java)只处理用户之间的 Agent、Environment 使用权，不要求双方同空间。借用者不能修改或转授资产。借用 Agent 使用所有者的模型，执行身份仍为实际用户；环境授权包含宿主配置的 MCP 和技能包运行能力，不授予配置读取权。共享 Agent 不自动共享其绑定环境。

### HTTP 路由速览

共享路径前缀为 `/api/platform/agents/{id}/shares` 或 `/api/platform/environments/{id}/shares`：

- 所有者用 `GET` 查授权列表，`PUT /{userId}` 授予另一启用账号。按 ID 升序锁账号，再核对资产归属；账号不可用返回 `403 ACCOUNT_UNAVAILABLE`，非自有资产返回 404，不能授给自己，重复授权返回 `409 ALREADY_SHARED`。不要求环境在线。
- 所有者用 `DELETE /{userId}` 撤回，受领人用 `DELETE /me` 放弃。撤回不要求受领人启用；关系不存在返回 404（`share`）。删除关系发出 `DirectShareRevoked`，不删除会话历史。
- Agent 的 `GET /me/cli-permissions` 返回当前有效的 `cliPermissions`：所有者取 Agent 上限，受领人取本人选择（默认 `READ`）与上限的交集，无有效授权则为空列表。只有受领人可以 `PUT /me/cli-permissions` 修改自己的选择，权限不得重复。双方账号启用且资产有效时，写入找不到直授行或超出上限返回 `403 CLI_NOT_GRANTED`。

[工作台资源入口](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/workbench/WorkbenchResourceController.java)提供 `GET /api/workbench/environments` 和 `GET /api/workbench/agents`，即使未加入任何空间也能查询。下列空间接口先检查成员资格，再复用同一份[资源投影](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/SpaceResourceProjection.java)：合并当前用户自有和有效借用资源，两端账号须启用且资产未删。个人配置列表只管理自有资源。

- `GET /api/spaces/{spaceId}/environments` 返回 ID、名称、所有者、连接状态、过期时间及能力，不含凭据和宿主配置。`READY` 仅表示连接就绪，具体能力看协商结果。
- `GET /api/spaces/{spaceId}/agents` 排除本人无权使用其绑定环境的 Agent，返回身份、所有者、CLI 可用性和上限、名称、描述、Driver、运行时及绑定环境的 ID、名称和就绪状态，不含模型配置、系统提示词或密钥。这里的 `cliAvailable` 仅对启用 Shell 的内置 Agent 为真，`cliPermissions` 是 Agent 上限，不是受领人的实际权限。

## 参考文档

- [Studio 数据模型](data-model.md)：空间所有权、成员外键与任务目标约束。

---

上级：[Studio](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
