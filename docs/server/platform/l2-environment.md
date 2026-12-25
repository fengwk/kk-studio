# L2 受管环境

创建执行环境（Environment）卡片只是在 Server 保存配置。宿主机上的 Daemon 兑换绑定码、建立连接并就绪后，Server 才能把请求发到该环境。断线会使路由失效，卡片和宿主工作目录仍可保留。

[环境服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment)管理卡片和路由，[`platform-daemon-server`](../../../server/platform/daemon-server/pom.xml) 处理与 Daemon 的通信。

## 卡片模型与直接删除流程

- **所有者与不可变名称**：每张 `Environment` 归创建用户所有（系统管理员无额外特权）。名称创建后不可修改，UUID 作为连接路由、任务亲和性与宿主机卡片目录的稳定标识；部分唯一索引（`where deleted_at is null`）保证未删除卡片在个人名下名称唯一。
- **在线保护与自动软删降级**：调用 `DELETE /api/platform/environments/{id}?expectedVersion=` 时先校验版本和在线状态。离线环境存在 `durable_work.required_environment_id` 引用时直接软删除；该引用因模块依赖方向不设外键，由应用查询。不存在 Work 引用时按下图尝试物理删除：

```mermaid
---
title: Environment 删除流程
---
flowchart TD
  Req["DELETE /environments/{id}"] --> Online{"环境仍在线？"}
  Online -- "是" --> Reject["拒绝 409 ENVIRONMENT_ONLINE<br>引导先在宿主机卸载断开"]
  Online -- "否" --> SP["SAVEPOINT 尝试物理删除"]
  SP -- "无历史引用" --> Phys["物理删除"]
  SP -- "外键冲突 23503" --> Soft["回滚保存点 → 软删<br>清空凭据 · 释放名称名额"]
  Phys & Soft --> Emit["广播 environment_deleted<br>发布环境失效领域事件"]
```

存在历史会话、定时排期或临时上传等外键引用时，系统自动降级软删除并清空注册令牌与绑定码，从主列表隐藏且立即释放同名名额。提交后广播删除通知断开残留连接并通知 IDE，领域事件监听器在提交后清理共享、暂停排期并停止失权运行。

## 在线路由租约、账号停用与宿主配置

环境卡片的备注与完整 Daemon 配置分别存储在 `description`、`config`。连接记录的 `last_seen_at` 表示连接活跃时间，与配置或运维事件更新的 `updated_at` 分开维护；释放连接时活跃时间按租约边界截断，不等同于元数据更新时间。

- **定位节点。** `environment_connection` 以 `environment_id` 为主键。`cluster_node_id` 指向持有连接的 Server 节点，另存 Daemon 实例 ID、路由代次、Noise 公钥、版本与宿主信息。准入后处于 `CONNECTING`，只有有效的 `READY` 租约可用于就绪路由。连接断开时，持有节点通过围栏校验后立即释放路由租约，其他节点可立即重新准入；不保留重连宽限租约。最近接受的 READY 宿主信息仍保留。路由由 `environment.registry.EnvironmentOwnerRoutes` 解析：在同一条 SQL 快照中读取 `environment_connection`、左连 `cluster_node`，并用 `EnvironmentRouteOwnerSql.eligible` 校验归属账号启用状态与授权代次；READY 与 runtime（CONNECTING/READY）共用同一模板。
- **避免旧连接覆盖新连接。** 就绪、心跳和断开都核对 `(environment_id, cluster_node_id, lease_token)`。普通心跳只续租，状态或配置错误变化时才发 `environment_changed`。租约自然到期没有写入通知，读取路由时仍须检查有效期。
- **账号停用可逆断开**：停用提交后，路由读取、续租和准入按数据库中的账号状态判定，停用不改写连接行，也不删除注册凭据或绑定。停用期间使用有效凭据重连返回 `RetryLater`。
  准入时在账号共享锁下记录归属账号的 `authorization_epoch`。停用会改变该值，即使同一毫秒内恢复，旧租约也会失效。Daemon 可凭原注册凭据获取新租约，无需重装。
  提交后广播通知提示各节点复核并立即关闭无效连接；通知丢失时，订阅恢复对账和心跳仍会关闭旧连接。
- **热配置与密钥补丁**：卡片支持在线编辑备注、Bash 路径、代理、全局规则路径、MCP、LSP 与 Local Agent 并发上限（`version` 同时作乐观锁与配置版本）。MCP 秘密环境变量与请求头经 `mcpSecretPatch`（`KEEP`/`SET`/`CLEAR`）提交，读取只回传布尔配置态。
- **宿主准备与事务外跨节点路由**：宿主准备（目录与运行时等）及目录列表、技能/规则发现等宿主查询由持有连接的节点执行；请求落在其他节点时，通过环境 RPC 转交；运行态与更新查询也由受管环境域按节点路由。准备好的宿主请求先按准备好的 Daemon 实例定位固定 READY 连接行，再经 `ClusterNodeRegistry.liveInternalOrigin` 取 owner 地址；它不合并为按环境查询当前 owner 路由。所有远程等待都在数据库事务外完成，避免占住连接池。
- **Daemon Grant 节点 RPC**：L3 作出授权决策并发起 Grant 同步或吊销；L2 受管环境域的节点 RPC 处理器负责相应跨节点调用。

## 主机软件与平台技能

Environment 根据本机软件和随包实现提供 Runtime。平台的类型目录只限定可以适配哪些程序；Server 不建 Runtime 表，不把探测结果当作持续有效的执行资格。访问以下接口需要当前环境的有效所有者身份，空间共享的执行权不包含管理权。路径相对 `/api/platform/environments/{environmentId}`。

| 请求 | 内容 |
| --- | --- |
| `GET /local-runtimes` | 查询安装状态、版本、支持状态与原生角色能力，不安装或升级软件。 |
| `POST /local-runtimes/{runtime}/inventory` | 指定绝对 `cwd` 和 `kind`（`models`、`skills`、`commands`、`tools` 或 `mcpServers`）。显式发起，可能加载原生插件。结果区分 `ok`、`unsupported`、`unavailable`，`partial` 标识不完整；最多 256 项，不下发原生配置或凭据。 |
| `GET /installed-skills` | 只读查看当前安装清单，每项含 `id`、`name` 和 `sha256`。 |
| `POST /sync-skills` | 无请求体。更新已安装且仍允许的技能，删除其余安装项，返回实际清单。 |

环境所有者才能管理该环境的技能副本。每轮有宿主的消息在读取 Agent 上下文前同步选中的技能；手动同步和仓库更新只刷新已安装项，不预装。上线、取消勾选、删除和共享关系变更会触发清理，只对在线（READY）的环境执行。通知可能丢失，每次同步都从数据库重新计算保留名单。保留名单由两部分组成：环境所有者，以及共享该环境的未归档空间成员，各自未删除 Agent 勾选的技能；环境所有者所在的未归档空间里，被共享的未删除 Agent 及其可委派子 Agent（传递闭包）勾选的技能，不包括这些 Agent 所有者的其他技能。停用账号的技能不保留。

## 一次性绑定码、安装卸载脚本与在线升级

- **30 分钟一次性绑定码**：所有者签发绑定码（数据库仅存 SHA-256 摘要，每卡最多一个待兑换码）；安装器通过标准输入交给 `kk-cli daemon bind`，兑换接口 `POST /api/daemon/bind` 原子写入新注册令牌摘要并清码。
- **免登录脚本端点**：
  - 安装脚本（`GET /api/platform/environments/{id}/install-script?os=`）：仅在 HTTPS 或回环 HTTP 下生成下载官方安装器的命令（绑定码通过 `KK_STUDIO_BIND_CODE` 环境变量传递，不进入 URL 或脚本正文）；非回环 HTTP 返回含错误退出提示的拒装脚本（`200 OK`）。
  - 卸载脚本（`GET /api/platform/environments/{id}/uninstall-script?os=&deleteCardData=`）：按需附加删除本机卡片目录开关，在统一外层操作锁 `~/.kk-studio/environments/install.lock` 保护下干净停服并移除目录。
- **受管在线升级**：`POST /api/platform/environments/{id}/update-daemon` 下发与当前 Server 版本一致的官方 GitHub Release。下发前确认目标平台的归档、校验文件、平台元数据与许可证文件齐全；安装器校验归档的 SHA-256，在完成 **120 秒**就绪检查与 **60 秒**稳定在线验证后才提交，失败自动回滚。

## `platform-daemon-server` 协议核心边界

`platform-daemon-server` 不依赖 Spring 或产品模块，专注无框架的线协议与连接会话状态机：

| 包 | 职责 |
| --- | --- |
| `platform.daemon` | 值对象、能力快照、运行态、升级命令与路径语法校验 |
| `platform.daemon.protocol` | [`control.proto`](../../../server/platform/daemon-server/src/main/protocol/control.proto) 等 9 份 Protobuf 协议、4 字节成帧与严格校验 |
| `platform.daemon.server` | 会话准入、租约核验、Grant 控制协议状态管理、在途调用追踪与退出回执确认 |
| `platform.daemon.transport` / `ide` / `relay` / `localturn` | Noise IK + Mux 上的控制/能力/中继/Local 回合流传输与受控 IDE HTTP 转发边界 |

## 参考文档

- [Harness Environment](../harness/environment.md)：Environment 原子能力目录、JSON Schema 唯一源与协议硬限额
- [连接与能力架构](../../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [Platform 数据模型](data-model.md)：Platform 持久化表的分层归属、索引约束与完整字段结构

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
