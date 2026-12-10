# kk-studio 整体架构重构方案

> 状态：目标设计，分层方向已定，原型与生产放行分别受 §10 门禁约束。落地方式：重写唯一 V1 Schema，空库初始化，不保留旧接口、旧数据与兼容层。现行行为以[系统设计](system-design.md)与 [V1__schema.sql](../schema/src/main/resources/db/migration/V1__schema.sql) 为准。

## 1. 目标与范围

成员带着自己的 Agent 和机器进入 ChatSpace 协作。每个会话固定在一台机器的一个目录上；平台负责协作、历史与调度，机器负责执行。

| 目标 | 本期结果 |
| --- | --- |
| 个人资产 | Provider、Model、Plugin、Agent、Environment 都属于 User；只有 Environment 与 Agent 可以共享到 ChatSpace |
| 会话绑定机器 | 每个 ChatSpaceSession 固定一个 `(Environment, cwd)`；不再有纯云端会话 |
| 两种 Agent | BuiltinAgent 使用平台模型与平台工具；LocalAgent 驱动宿主上的原生 CLI（claude、codex、opencode、pi、antigravity） |
| 宿主能力统一出口 | `kk-cli` 提供空间与历史查询、跨环境文件与命令、宿主 MCP、个人 Plugin |
| 通信统一 | 服务端通知统一为 `NotificationBus`；所有长连接统一为 `MuxChannel` 协议 |
| 工作台 | 完整交付前后端：空间、成员、共享与个人资产管理，目录和会话、Branch/Fork、双 Driver 交互、附件与 IDE、Canvas 和定时任务 |
| 保留 | Canvas、四个构建期 Plugin（comfyui、media、opencli、minimax-mavis）、Durable Work、Harness 内核账本、Storage |

前端沿用现有工作台的布局、视觉与组件，重接实际 API、订阅与上传链路；在相应控件中表达授权、忙闲、提问/审批、停止与退出未确认、运行时能力、附件可用性。刷新、复制标签页及切回 Thread 能重建相应视图或订阅。

本期不做：

- 浏览器 IDE 经 Service Worker 直连 Daemon。IDE 继续走 Studio 网关，网关到 Daemon 的数据面改用 `MuxStream(ide)`。
- 把资源共享给 ChatSpace 以外的范围；共享 Provider、Model、Plugin。
- LocalAgent 的按次工具审批；屏蔽宿主原生 Skill。
- 工作台视觉重设计和已有部署的数据迁移。

## 2. 术语

代码、Schema、API 与文档统一使用下列英文术语。

| 术语 | 含义 | 区分 |
| --- | --- | --- |
| `User` | 登录账号，个人资产的所有者。角色为 `ADMIN` 或 `USER` | `ADMIN` 只管理账号与系统设置，不因角色获得任何 ChatSpace 内容或他人资产 |
| `LoginSession` | 浏览器登录凭据 | 与下面三种 Session 无关 |
| `ChatSpace` | 协作空间，有成员（`OWNER` / `MEMBER`）、目录、会话、Canvas、定时任务，以及成员共享进来的 Environment 与 Agent | 不是磁盘目录 |
| `ChatSpaceSession` | 放在 ChatSpace 目录中的会话，固定 `(environment, cwd)`，一对一关联一个 `HarnessSession` | 只记录“放在哪、在哪执行”，不保存对话 |
| `HarnessSession` | 引擎层的对话树：append-only Entry 树与多个 Thread | 不认识 User、ChatSpace 与权限 |
| `Thread` | HarnessSession 中的执行线程。执行根 Thread 是一条可见分支；子 Thread 是 Subagent | Branch：同一 HarnessSession 新建执行根，沿用同一 `(environment, cwd)`。Fork：复制历史到新的 ChatSpaceSession，可换 `(environment, cwd)` |
| `Actor` | 该次操作的发起人：发消息或运行 Canvas 的成员、定时任务的创建者 | 冻结在已接受操作中；个人 Plugin 归 Actor，模型账单可归 Agent 所有者，继续执行仍依赖当前授权 |
| `NativeSession` | LocalAgent 使用的原生会话历史及其 ID | 不等于 HarnessSession，也不等于一次回合的进程或句柄；复用按 §6.4 |
| `Environment` | 属于某个 User 的宿主卡片（UUID），对应一个 Daemon 进程 | 一个 Daemon 进程只连一个 Studio；同一台物理主机可安装多张卡片 |
| `BuiltinAgent` | `driver = builtin` 的 Agent：平台模型、平台工具、平台组装的 System Prompt | 技能来自目标 Environment 的 `~/.agents/skills/` 与 `<cwd>/.agents/skills/` |
| `LocalAgent` | `driver = local` 的 Agent：驱动宿主原生 CLI，保留原生提示词、规则文件、工具与技能 | 接口与 Schema 不出现底层适配库的名字 |
| `Plugin` | Studio 进程内的构建期插件（comfyui、media、opencli、minimax-mavis），配置与凭据按 User 隔离 | 凭据只在 Studio 服务端使用 |
| `IdeTabSession` | 浏览器标签页恢复 VS Code 视图用的标识（`browserSessionId`） | 不是认证凭据 |
| `ExecutionHandle` | Daemon 为一次执行签发的临时令牌，供执行中的 `kk-cli` 证明身份 | 只在本机有效 |
| `Temp` | 工作目录下由 Daemon 管理的临时文件区 | 与 Studio 对象存储中的正式附件分开 |
| `NotificationBus` | Studio 节点间的通知接口，只传唤醒与失效提示 | 不承载业务事实 |
| `MuxChannel` / `MuxStream` | 认证后的多路复用连接 / 连接内的独立逻辑流 | 业务类型由 `streamType` 区分 |

## 3. 分层与模块

### 3.1 依赖方向

依赖只向下。下层需要上层参与时，由下层定义窄接口、上层实现。web 是唯一的 Spring 组合根，不放业务规则；harness 各模块不依赖 Spring、JDBC、SQL，也不认识 User 与 ChatSpace。

```mermaid
flowchart TD
    Web["L5 web<br/>Spring 组合根"]
    Apps["L4 apps<br/>chat-space、ide<br/>canvas/runtime<br/>canvas/spi"]
    Plugins["plugins/*<br/>comfyui、media<br/>minimax-mavis、opencli"]
    Platform["L3 platform<br/>runtime、daemon-server<br/>plugin-api"]
    Harness["L2 harness<br/>agent-builtin、agent-local<br/>runtime、model<br/>environment"]
    Base["L1<br/>common、mux、work"]

    Web --> Apps --> Platform --> Harness --> Base
    Web -.->|"运行时加载"| Plugins
    Plugins -->|"plugin-api"| Platform
    Plugins -.->|"Canvas 插件用 canvas/spi"| Apps
```

图中只画层间方向：上层也可以直接使用更下面的层，同一层内也有依赖。下表列出各模块生产代码直接使用的其他模块，省略 common（除 mux 外，所有模块都使用它）：

| 模块 | 直接使用 |
| --- | --- |
| web | 全部 apps 与 platform 模块；harness/agent-builtin、harness/runtime、harness/environment；mux、work；运行时加载 plugins/* |
| apps/chat-space | apps/canvas/runtime；platform/runtime、platform/daemon-server、platform/plugin-api；harness/runtime、harness/environment；work |
| apps/canvas/runtime | apps/canvas/spi；platform/runtime、platform/plugin-api；work |
| apps/ide | platform/runtime、platform/daemon-server；harness/environment |
| plugins/* | platform/plugin-api；comfyui、media、opencli 另用 apps/canvas/spi |
| platform/runtime | platform/daemon-server、platform/plugin-api；全部 harness 模块；work |
| platform/daemon-server | harness/environment；mux |
| harness/agent-builtin、harness/agent-local | harness/runtime、harness/model、harness/environment |
| harness/runtime | harness/model、harness/environment |

apps/canvas/spi、platform/plugin-api、harness/model、harness/environment 与 work 只使用 common；mux 不使用其他模块。

### 3.2 模块职责

| 模块 | 职责 | 相对现状的变化 |
| --- | --- | --- |
| [common](../common/pom.xml) | 领域错误、严格 JSON、URI、`ResourceRef`、`ResultContent`、`InputSchema`、`WorkState`；`NotificationBus` 接口 | 新增 `NotificationBus` 接口 |
| [mux](../mux/pom.xml) | `MuxChannel`、`MuxStream`、`MuxTransport` 接口与帧编解码、流控、`NoiseTransport`、跨语言 golden 夹具 | 新增；Go 与 TypeScript 各有一份同协议实现 |
| [work](../work/pom.xml) | 独占 `durable_work` 队列读写、租约和有界调度；claim 仅保留必需的只读环境路由关联 | 唤醒改为通过 `NotificationBus` 发布 |
| [schema](../schema/pom.xml) | 唯一 V1 基线（设计目标 50 张表）、seed、契约探针 | 重写 |
| [harness/environment](../harness/environment/pom.xml) | `EnvironmentId`、宿主能力目录、`EnvironmentCapabilityTransport` | 新增 `agent.context` 能力（§6.2） |
| [harness/model](../harness/model/pom.xml) | 四种模型协议、SSE、用量与定价 | 不变 |
| [harness/runtime](../harness/runtime/pom.xml) | 内核状态机、命令与查询、Driver 注册、Work 处理器 | 见 §6.1 |
| [harness/agent-builtin](../harness/agent-builtin/pom.xml) | `BuiltinAgentDriver` | 适配多 Driver 存储与受限 `DriverCommit` |
| [harness/agent-local](../harness/agent-local/pom.xml) | `LocalAgentDriver`、私有存储端口、宿主执行网关端口、`LOCAL_TURN` Work | 新增 |
| [platform/plugin-api](../platform/plugin-api/pom.xml) | 插件 SPI：身份、配置、按 User 隔离的凭据、资源、`PluginTool` 与产品贡献 | 删除 `harnessContributors()`；插件工具改为 `PluginTool` 贡献，不再依赖 harness-runtime |
| [platform/daemon-server](../platform/daemon-server/pom.xml) | Daemon 接入：`MuxChannel` 端点、控制协议、中转、IDE 与 LocalAgent 的 Daemon 侧调用 | 删除 HTTP/2-over-WebSocket 与 `EnvironmentTunnel` |
| [platform/runtime](../platform/runtime/pom.xml) | 账号、个人目录（Provider/Model/Agent）、Environment、插件宿主、Storage、通知、集群、Harness 存储与 Driver 适配、配置同步、系统设置 | 资产按 User 所有 |
| [apps/chat-space](../apps/chat-space/pom.xml) | ChatSpace、成员、共享、目录与排序、会话放置、定时任务；实现平台定义的窄查询和使用资格锁定端口 | 重写 |
| [apps/canvas](../apps/canvas/pom.xml) | Canvas 图谱、命令、Function Run | Function Run 记录 Actor，使用 Actor 自己的 Plugin |
| [apps/ide](../apps/ide/pom.xml) | IDE 视图、快照、同源网关 | 网关到 Daemon 改用 `MuxStream(ide)` |
| [plugins](../plugins/pom.xml) | comfyui、media、opencli 提供 Canvas 函数；minimax-mavis 提供 `PluginTool` | 不再依赖 harness-runtime |
| [web](../web/pom.xml) | 组合根、HTTP 边界、`/ws/client` 与 `/ws/daemon` 端点 | 应用事件走 `/ws/client` 的 `events` 流 |
| [daemon](../daemon/README.md) → `kk-cli` | 宿主唯一 Go 可执行文件 | 见 §7；复用 [internal/native](../daemon/internal/native/)、[internal/ide](../daemon/internal/ide/)、[internal/runtime/journal.go](../daemon/internal/runtime/journal.go)；删除 `h2xconnect` |

Catalog 在同一物理事务内通过所属领域的窄仓储操作目录与冷却，不强转 Harness 事务类型，不解释产品外键名。Work 客户端在调用方事务中通过 `work` API 登记或删除调度项，不直接写队列表。IDE 只依赖平台的视图与使用授权，不依赖 ChatSpace 实现；`mux` 不解释角色或业务命令。

## 4. 所有权、共享与授权

### 4.1 资源归属

| 资源 | 所有者 | 可共享到 ChatSpace | 说明 |
| --- | --- | --- | --- |
| Provider、Model、ModelGroup | User | 否 | 凭据只用于所有者的 BuiltinAgent，以及所有者共享出去的 BuiltinAgent（§4.3） |
| Plugin 配置与凭据 | User | 否 | `kk-cli plugin` 与 Canvas Function Run 都使用 Actor 自己的 Plugin |
| Agent | User | 是 | 见 §4.3 |
| Environment | User | 是 | 见 §4.4 |
| ChatSpaceSession、Canvas | ChatSpace | — | 成员共同维护 |
| ChatSpaceSchedule | ChatSpace 内的创建者 | — | 当前仍是成员的创建者可编辑、启停、手动运行；空间 OWNER 可暂停或删除 |

### 4.2 统一授权规则

所有空间操作先验账号启用且是当前成员，再验对象属于该空间及动作所需权限。个人独立使用自己的 Environment 不要求关联空间。`canUseEnv(u,E,S)` 与直接选择的 `canUseAgent(u,A,S)` 要求资产未归档、所有者启用，以及自有或当前共享到 S（分享者仍是成员）；独立个人入口只接受自有。经父 Agent 委派按具体 `agent_subagent` 边授权（§6.4），不是对子 Agent 的独立选择权。

平台定义只读查询和业务事务内锁定本次使用资格两个窄入口；ChatSpace 提供成员、共享和放置，平台提供所有者与资产可用状态。准入冻结 Actor、资源及其所有者、空间和授权来源（自有、直接共享、父回合与委派边）。依据执行快照和现有关系导出授权依赖，不引入通用 ACL 表。

| 操作 | 在上述前提下还须满足 |
| --- | --- |
| 查看目录、历史、Canvas，读取正式会话附件 | 使用服务端可见投影；附件另验来源持有边，Temp 访问按 §7.6 |
| 新建 ChatSpaceSession | `canUseEnv`；Environment 在线且 `cwd` 是该宿主存在的绝对目录 |
| 空闲发送、新建执行 Branch | `canUseEnv`、`canUseAgent`；发送按 §5.2 验当前状态 |
| 忙时追加、停止、回答、审批、修改 YOLO | 是目标执行的 Actor，且当前执行授权仍有效；验证具体目标和状态（§5.2–5.3）。系统撤权 Stop 独立于用户权限 |
| 手动压缩 | 支持该能力且具备执行资格；空闲按 head CAS，活跃时按运行时支持的目标状态、Actor 和 `turnId` 校验 |
| Fork | 源可读，目标空间有成员资格，目标满足新建会话的 `canUseEnv`、在线与目录条件；只复制可见历史（§4.3） |
| 改名、移动、删除会话与 Canvas | 校验对象版本和状态；未结算的执行禁止深删；不动宿主文件，不要求源 Environment 共享 |
| 编辑 Canvas；运行 Canvas Function | 按版本编辑；运行使用 Actor 自己的 Plugin |
| 打开 IDE、访问 Environment 文件（含 Temp 上传、读取） | `canUseEnv`；IDE 另验该视图及当前 binding，文件操作另验受管路径或操作引用 |
| 执行中调用 `kk-cli` | 由句柄查不可变执行身份，复核当前授权和具体操作范围 |
| 定时任务：查看 | 对象属于当前空间 |
| 定时任务：编辑、启用、手动运行 | 创建者本人；保存目标与实际触发分别验证发送资格 |
| 定时任务：暂停、删除 | 创建者本人或空间 OWNER |

未共享源 Environment 不妨碍其他成员读取、Fork 或整理产品内容，但不能在该环境执行、进 IDE 或读取其 Temp。

### 4.3 共享 Agent 的语义

共享 Agent 等于授权空间成员以该 Agent 的配置执行：

- 使用者不能修改模型与运行参数。自己的 Agent 可以在发送时换成自己名下的其他 Model（LocalAgent 可换 `model`、`effort`）。
- 共享 BuiltinAgent 调用模型时使用**所有者**的 Provider 凭据与额度。凭据本身不暴露给使用者。
- 共享 Agent 所声明的 Subagent 只能经该父回合委派，按资产所有者配置执行（§6.4）。其他人读取 Agent 目录只得到 `id`、`name`、`description`、`driver`、`runtime`。执行中的 `kk-cli plugin` 仍用 Actor 自己的凭据。
- 原始 Harness 账本只供内部审计和同一获准执行恢复。服务端统一投影供 UI、WS、Debug、请求预览、`session history/export`、Fork 和宿主历史物化；按历史条目实际来源与当时的配置所有者判定，不按当前 Agent 所有者推断。普通投影不返回私有 SYSTEM、冻结 Provider 请求、原生诊断或句柄；明确获准的诊断视图仍剔除秘密，私有指令仅其所有者可读。
- 跨 Actor、Agent 或 Provider 重建模型上下文时只选择明确可共享的消息和结果，重新生成当前指令，不取旧原始账本作为请求输入。Fork 不转移执行权、历史 YOLO 或私有配置读取权；复制正式附件先验源可读且有权使用该引用，再为目标建立 retain。Temp 只按 §7.6 访问，不能通过复制历史恢复已过期的文件。

### 4.4 共享 Environment 的语义

共享 Environment 等于把该 Daemon 运行账号在这台机器上的权限交给空间成员使用，包括：

- 文件读写、命令执行、IDE；
- 宿主上原生 CLI 的登录与订阅额度：成员的 LocalAgent 在这台机器上运行时，消耗的是该 OS 账号已登录的 claude/codex 等账号；
- 环境配置的宿主 MCP（Studio 保管并下发密钥，只在宿主使用；成员在目录中只能看到 server 名称与说明）。

Daemon 不提供文件系统沙箱；回环与同一 OS 账号都不是不同用户间的安全隔离边界。需要隔离的信任域，使用独立 OS 账号或容器分别运行 Environment。

### 4.5 ChatSpace、成员与视图

- 每个 User 首次进入工作台时，在同一事务内创建个人默认 ChatSpace 并成为 OWNER；`default_for_user_id` 唯一约束防止并发重复创建。默认空间不能归档。
- 任何 User 都可以创建 ChatSpace 并成为 OWNER。OWNER 从用户目录选择已启用的账号加入（用户目录只返回 `id` 与 `username`），并管理改名、归档与恢复、成员与角色。最后一个 OWNER 不能退出或降级。
- 归档只把空间收进归档列表，不暂停定时任务；归档前提示仍启用的定时任务。
- `ADMIN` 管理账号与系统设置（含 STUN 地址、存储与网络设置），不获得空间成员资格。

| 视图 | 显示 |
| --- | --- |
| 目录 | 本空间全部分组、会话与 Canvas；分组段与内容段各自支持同级拖拽排序 |
| 环境 | 自己的 Environment，以及共享到本空间的 Environment |
| 状态 | 自己作为 Actor 最近执行的 Thread（运行中、等待我处理、失败、完成） |
| 定时 | 本空间全部定时任务；创建者管理自己的任务，空间 OWNER 也可暂停或删除 |

## 5. 协作与并发

### 5.1 Thread 忙闲与当前 Actor

执行根 Thread 有已接受未消费的开轮命令、回合未结束（含待恢复与待人工交互）、未结算 Join，或仍须等待的外部执行时为“忙”。未消费时当前 Actor 取已接受命令的身份；开轮后取本回合的 TURN_START，不读上一轮推断。逻辑终态、外部退出与放弃等待分别记录（§5.6、§6.3）。

同一 ChatSpaceSession 的不同执行根 Thread 互不阻塞。多人在同一目录并行修改文件时的冲突由用户自己处理（Git 等），平台不做隔离。

### 5.2 发送

发送声明意图，携带 `Idempotency-Key`、内容和可选附件回执（§7.6），两类请求不互相降级：

1. **开启新回合**：携带 `expectedHeadEntryId`（预期空闲 head）、`agentId` 和可选的本人 Agent 覆盖。按 §5.4 持执行根锁，复核空闲和 head CAS，在同一事务接受选择、用户消息、命令、附件回执消费与 Work。两个不同请求基于同一空闲 head 时最多一个成功；另一方收到 409，前端保留草稿，不自动改作忙时追加。
2. **忙时追加**：显式指向活跃的 `turnId`，只能由仍获准的 Actor 提交，不能变更 Agent；Builtin 排入下一轮，Local 只在运行时已证实支持 steer 时插入，否则由 Studio 持久排队到下一轮（原生侧不另排同一输入）。接受项用稳定交付 ID 记录归属与方式；宿主已接收或投递结果未知时按原交付对账，不自动重投到同一或下一回合。失效目标返回 409。
3. 持锁先复核当前授权，再按同 Actor、同作用域、同键及同请求摘要回放已接受结果；同键不同摘要冲突。只有新请求比较 CAS 或目标仍活跃，不重复消费附件或投递输入。复用与交接按本次输入接纳**前**的历史切点判断。

`/agent` 只在前端修改本地草稿的 Agent 选择，不发请求。它是产品命令，优先于原生 CLI 的同名命令（例如 pi-base 的 `/agent`），后者在 Studio 输入框中不可用。

### 5.3 停止、回答与 YOLO

- 持执行根锁按 §4.2 校验授权和目标：Stop 指定 `turnId`，回答指定 `turnId` 与 `questionId`，审批指定 `turnId` 与 invocation。逻辑终态后如仍有该代外部任务，可 Stop 原执行，不再接受输入或回答。迟到、重复或已失效的交互不作用到下一回合；接受回执按 §5.2 幂等重放。
- BuiltinAgent 的工具审批开关（`yolo_enabled`，作用于执行根 Thread）由仍获准的当前 Actor 针对该执行修改；新 Actor 接手及 Fork 均从关闭开始。
- LocalAgent 只呈现当前运行时和版本支持的挂起操作，不提供 Studio 按次工具审批；收到停止意图后不接受新的回答或追加。

### 5.4 锁顺序

同一物理事务先取齐需要的上层锁，再进入 Harness；同类多行按稳定键（UUID 升序），不在获取下层锁后补取上层锁：

```text
studio_user（Actor + 各资源所有者）
→ chat_space（结构与成员变更用排他锁） → chat_space_member
→ 资产行与委派边（Environment、Agent 等） → 共享关系行
→ 业务涉及的放置 / Schedule / Canvas 行（按固定表序）
→ Harness Join 准入锁（如需） → 涉及的执行树锁（根 ID 升序）
→ SESSION → THREAD（执行根 FOR UPDATE）→ COMMAND → DRIVER → TOOL
→ WORK（经 work API）
```

准入侧用共享锁锁住当前资格，撤权侧按同序取冲突锁。预读只用于发现要锁的对象；使用 Read Committed 在守卫锁到位后用新查询读取权威关系、版本和受影响记录，不能沿用预读的依赖集合。若复核发现还需反序取锁则回滚冲突。若内核路径使用 Repeatable Read，必须避免在旧快照上继续授权，`40001` 回滚并返回可重试冲突。目录结构修改在空间锁内推进 `tree_version`；最后一名 OWNER 的退出、降级和成员移除在同一空间锁内串行检查。放置的目录基准不变；存在性探测与其他宿主 I/O、Provider 调用、网络取消均不进持锁事务。保留内核在同一执行树锁下向父 Thread 交付 COMMAND 的窄例外及 TOOL 调用序。

### 5.5 撤权

**按失效的授权依赖撤权，不只按 Actor 匹配。** 与准入、定时触发按 §5.4 串行：撤权事务记录受影响执行的系统 Stop 意图（含子代与已接受未启动项），暂停依赖任务并删除相应排期 Work；提交后取消执行、失效句柄并关闭受影响 IDE、订阅和点对点受保护流。系统 Stop 不冒充原 Actor。撤权之后不再受理受影响的动作；取消请求与物理退出是不同事实。

| 事件 | 需要重算并撤销的资格 |
| --- | --- |
| 成员退出或被移出空间 | 删除其在这个空间的共享行（FK CASCADE）；收回其成员资格和他人经这些共享取得的资格。两者所支撑的执行、定时任务和访问都受影响 |
| 取消共享、资产归档或委派边撤销 | 收回该共享、该资产或该边支撑的资格及派生资格；定时任务按其配置目标实际依赖判定 |
| 账号停用 | 失效其全部 LoginSession，收回其作为 Actor/创建者的资格，以及所有使用其资产与委派的资格（即使实际 Actor 是他人）；共享行可保留，但资产不可用 |

通知只作快速失效提示；已绑定的 IDE、WS、直连文件/执行流有短期授权复核期限，通知命中立即失效，重连/续期回读当前路由、授权和停止状态。到期无法向权威状态复核则停止受保护流，不依赖通知必达。已交付副本或未过期的预签 URL 无法远程收回。

### 5.6 宿主离线

失联不等于退出，也不允许按新 Worker 租约另起同一回合。有执行待确认时，重连应对账原执行；或由仍获准的原 Actor 显式放弃等待，解除 Thread 的等待，作废旧执行授权及 NativeSession 绑定，但仍保留未确认退出记录，不用作深删或复用的退出证据。迟到回执只归原执行。原 Actor 已失权且无法取得退出证据时，其他成员可 Fork 已完成的可见历史，不能代签退出或放弃等待。

### 5.7 定时任务

| 目标类型 | 字段 | 运行行为 |
| --- | --- | --- |
| `NEW_SESSION` | 可选分组、Environment、`cwd`、Agent、消息 | 新建 ChatSpaceSession 并发送 |
| `CONTINUE` | Thread、Agent、消息 | 在 Thread 当前 head 上发送 |
| `BRANCH` | Thread、Agent、消息 | 从 Thread 当前 head 新建 Branch 并发送 |

定时触发与手动运行都以创建者为 Actor，按 §4.2、§5.2、§5.4 复核资格与目标；准备前记录本次目标 head，若锁内发现切点变化则按冲突处理。忙时记 `SKIPPED (BUSY)`，不自动追加。永久失去资格时保留暂停的任务和既有运行记录，删除排期 Work；重新启用须由当前仍具资格的创建者发起。时区、补跑窗口、去重键与运行记录沿用现有算法；下一次触发时间只存在 `durable_work.available_at`。

## 6. Harness 与两种 Driver

### 6.1 内核调整

1. **回合身份及选择**：接受命令时冻结 `turnId`、Actor、Agent 快照（含所有者、配置版本、生效运行参数）、Environment/cwd、授权来源和接纳前 head；开轮写入 TURN_START 或由其引用同一持久快照。内核不解释授权，只记录不透明标识；环境亲和用于 TOOL 与 Driver Work。仅插件内部提示任务允许无环境（§6.5）。
2. **删除 Thread 级环境设置**：删除 `SET_ENVIRONMENT` 命令与 SETTINGS 中的 `environmentName`。执行选择命令改为 `{agentId, modelOverride?}`。
3. **命令记录提交者**：`harness_thread_command` 新增 `submitted_by`（不透明 UUID）。
4. **多 Driver 存储装配**：[PostgresqlHarnessStore.java](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlHarnessStore.java) 按 `driverId` 注册私有存储工厂。Work 按类型围栏；Thread 两阶段深删按所有曾留有状态的 Driver 及其 Work 清理，不只查当前 Agent。
5. **Driver Work 可声明环境亲和**：[WorkTargetType.java](../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/spi/work/WorkTargetType.java) 的 `driver(...)` 增加 `environmentAffinity` 参数。
6. **收窄 Driver 回调**：[AgentDriver.java](../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/spi/driver/AgentDriver.java) 的事务回调只拿到窄 `DriverCommit`（追加 Entry、登记工具调用/提问、提交退出证据等）与仅操作自身私表的端口；私有接口不继承公共事务，不旁路写 Entry。内核独占 head、Work、Join、Stop/exit 的公共提交规则，私有与公共写入同一数据库事务；实时事件不替代持久 Entry。
7. **MESSAGE 载荷**：用户消息可记录 `injectedContext`（Local 的 `<system-reminder>`），助手消息可含 `NativeToolCall`（工具名、输入、输出、状态、退出码、文件变更），表示原生 CLI 自己执行的工具，不对应 `harness_tool_invocation`。两者的可见部分按 §4.3 投影，原始注入与调试记录不进入普通响应。

### 6.2 BuiltinAgent

配置：

| 字段 | 说明 |
| --- | --- |
| `name`、`description` | `name` 在所有者内唯一 |
| `system_prompt` | 角色提示词 |
| `default_model_id`、`variant` | 引用所有者的 Model 或 ModelGroup |
| `tools` | 从内置工具选择：`read`、`edit`、`write`、`shell`、`grep`、`find`、`lsp_goto_definition`、`lsp_workspace_symbols`、`lsp_java_decompile`、`task`、`ask_user`。`shell` 使用宿主 `process.exec`，默认传会话的绝对 `cwd` 作为实际启动目录，不使用 Daemon 启动目录；宿主 `workdir` 保持绝对路径契约 |
| `skills` | 技能名称字符串列表；空列表表示不使用技能 |
| Subagent | 所有者的其他 Agent（`agent_subagent` 表），可以是 BuiltinAgent 或 LocalAgent |

技能与规则文件：

- 用户用宿主的标准 `npx skills` 安装；安装范围（项目或 `-g` 用户范围）与目标 agent 独立选择。Builtin 扫描 `~/.agents/skills/` 和 `<cwd>/.agents/skills/` 中实际可读的 `SKILL.md`，限制大小与链接范围；项目技能优先于同名用户技能。Studio 不封装安装。
- 首发、定时、续作使用同一准备边界：先验证资格与选择，在数据库事务外按精确 `(environmentId,cwd,配置版本)` 调 `agent.context`，获取所选技能的 `name`、`description`、绝对路径和规则；再在短事务按 §5.4 复核授权、选择、配置版本与 head，冻结有效上下文。慢或不可用的宿主不占用内核锁，不将读取失败冒充空规则；无环境内部任务跳过全部宿主上下文。
- 主机上找不到的技能不进提示词，记解析诊断但不阻止运行。规则来源为全局 `~/.agents/AGENTS.md`（可配 `daemon_config.builtinAgentsMdPath`）及 `<cwd>/AGENTS.md`，读取有长度上限；Daemon 基于源文件变更失效缓存。

System Prompt 按稳定程度从高到低组装，未启用或为空的段落省略：

| 顺序 | 段落 | 内容 |
| --- | --- | --- |
| 1 | Agent 角色 | `system_prompt` |
| 2 | 协作与环境 | ChatSpace、Session、Thread、Environment、`cwd` 的含义；当前 `chat_space`、`session_id`、`thread_id`、Environment 名称与 OS/架构、`cwd` |
| 3 | `kk-cli` | 启用 `shell` 时出现：可在 shell 中使用 `kk-cli` 及 `--help`；列出可用的 MCP server 与 Plugin 名称 |
| 4 | 技能 | 启用 `read` 且有可用技能时出现：pi 标准说明与 `<available_skills>`（`name`、`description`、`location`） |
| 5 | Subagent | 启用 `task` 且有 Subagent 时出现：委派原则与 `<available_subagents>` |
| 6 | 宿主规则 | `~/.agents/AGENTS.md` 与 `<cwd>/AGENTS.md`，标注来源路径 |

SYSTEM Entry 记录基线与变化；同一授权与内容下保持字节一致，以利用前缀缓存。按 §4.3 向模型回放 Local 历史时，只将允许共享的 `NativeToolCall` 摘要转为文本，不伪装成模型协议工具调用。保留压缩后重试，区分模型调用确定未发出与结果未知，不因丢 ACK 重复提交。发送本身不把图片当模型输入；宿主图片由 Builtin `read` 显式读取，按本次冻结的档位处理（§7.6）。

### 6.3 LocalAgent

配置：

| 字段 | 说明 |
| --- | --- |
| `name` | 所有者内唯一 |
| `runtime` | `claude`、`codex`、`opencode`、`pi`、`antigravity` |
| `model`、`effort` | 可选；为空时使用本机 CLI 默认值 |
| `nativeAgent` | 可选；选择原生 CLI 定义的 agent。映射由 1A 核验，不支持的运行时在保存时拒绝；启动时复核目标宿主的实际能力 |
| `launchArgs` | 可选的命令行参数数组，不经过 shell 拼接，不得放密钥；不接受命令行参数的运行时（如 pi）在保存时拒绝 |

LocalAgent 没有 `system_prompt`、`tools`、`skills`、Subagent 配置。原生提示词、`CLAUDE.md` 与 `<cwd>/AGENTS.md` 等规则文件、原生工具、原生技能都按 CLI 自身行为生效。

Daemon 的 `LocalRuntimeHost` 负责能力探测、开轮、挂接、取消与回收，并按能力暴露本回合 steer、专用压缩/原生命令、回答等操作。Thread 快照（HTTP 与 WS 同形）以 `localRuntimeCapabilities` 给出已证实的 steer、原生回答、手动压缩与原生 Agent，未证实即不支持；支持 steer 时忙时输入插入当前回合，否则持久排队到下一回合。适配层封装固定版本的 OAR（Apache-2.0，要求 Node ≥ 24），由 `internal/native` 监管本回合进程范围。优先使用 code-server 归档中经实测满足要求的 Node；否则在 Daemon 发行包中单独固定 Node 24。原型可以使用记录来源及版本的开发 Node，不能替代实际发行归档验收。Studio、Schema、产品 API 不依赖适配库。

一个回合的执行链：

```mermaid
sequenceDiagram
    participant API as Studio API
    participant H as Harness<br/>LocalAgentDriver
    participant W as LOCAL_TURN Worker<br/>owner 节点
    participant D as Daemon<br/>LocalRuntimeHost
    participant N as 原生 CLI

    API->>H: 接受发送（命令与 Work）<br/>消费后持久化 TURN_START<br/>与 LOCAL_TURN Work
    W->>W: 按当前 READY 路由<br/>领取 Worker 租约
    W->>D: LOCAL_TURN_START<br/>(turnId, 冻结计划, 启动授权)
    D->>D: journal 持久接受并去重
    D->>N: 本回合受管进程<br/>按原生 ID 恢复或新开历史<br/>投递一次
    D-->>W: agent-turn<br/>（stream epoch, journal cursor）
    W->>H: Entry 与消费 cursor<br/>同事务提交
    N-->>D: turn_ended
    D-->>W: 逻辑终态，句柄失效
    W->>H: TURN_END（不代表退出）
    D->>D: 监管回收进程和该代子任务<br/>记录可证实退出
    D-->>W: 独立退出回执<br/>（可晚于 TURN_END）
    W->>H: 该代退出结算
```

- `LOCAL_TURN` 是 `environmentAffinity = true` 的 Driver Work。Worker 租约只允许当前合格节点提交结果（旧 Worker 围栏拒写），不是 START 许可或退出证据。启动资格绑定 `turnId`、冻结计划及原宿主实例/路由代次；Daemon 在启动和投递前持久接受。Studio 每份冻结启动许可最多发送一次 START。Daemon 用原授权和计划对账；同身份的不同计划被拒绝。已发送但未确认受理时，Studio 向原路由查询并封存尚未接纳的许可，只有足以挡住迟到 START 的证明才确认未启动。回执丢失、新 Worker 领取和宿主换代只对账，不重发 prompt，也不创建第二个同 ID 执行。
- 启动默认**一回合一个受管进程范围和临时句柄**，不是每回合重置原生历史。`turn_ended` 结束逻辑回合、失效句柄并触发正常回收。仍由该次执行负责的后台任务与远程命令按操作身份登记；只有监管层关于该代受管范围或该操作的退出证据才能结算。Abort 被接受、`Dispose` 返回、Daemon 重启或断线都不能代替退出。若实测某运行时需要保活，只有可界定并独立结算回合任务且可安全注入每回合凭据才启用；空闲容器不计忙，未结算的回合子任务仍须等待或按 §5.6 处理。每张 Environment 的受管本地执行共享并发上限（`daemon_config.localAgent.maxConcurrentSessions`，默认 4，含子委派）。
- 等待提问、节点排空或领取节点崩溃不改变宿主执行身份。优雅排空到期时节点交出 Work 与环境租约，不向宿主发送取消，由接管节点重挂同一执行；后续合格 Worker 用 `turnId`、原执行/流标识和已提交的 journal cursor 对账。Worker 更换不重置 journal cursor。原生 `seq` 仅在该事件源的 stream epoch 内有意义，重启或重新打开产生的新 epoch 不能接成旧流。只有同源且正文完整时补发，Entry、状态和消费 cursor 同事务提交后才 ACK；增量仅实时显示。
- 复用 Daemon journal 持久化接受、状态、待投递输入/回答及未 ACK 的必要事件和退出回执；保留按时间和大小有界，协议显式区分已确认未启动、已接受、正文已裁剪、已超保留窗、未知。正文缺失不推进消费 cursor；保留已提交历史，标明缺口并结算或报告未确认，不将已删除日志当作未启动。等待提问持久记录原 `questionId`、`turnId` 和答案幂等回执，进程退出后失效。
- 默认消息附件只给受管路径或引用；按 §7.6 处理有效 Temp 和正式附件，不自动追加原生图片输入。

运行时差异与平台约定（能力须按安装版本、扩展和宿主探测；下表是适配预期，不是验收声明）：

| 能力 | claude | codex | opencode v2 | pi | antigravity | 平台约定 |
| --- | --- | --- | --- | --- | --- | --- |
| 流式文本、推理、工具 | 有 | 有 | 有 | 有 | 有 | 映射为实时增量与 Entry |
| 执行权限 | 非交互放行 | 非交互放行 | 非交互放行 | 非交互放行 | 非交互放行 | 按宿主 OS 权限运行，不提供按次审批 |
| 向人提问 | ≥ 2.1.274 | ≥ 0.107.0 | 无 | 无 | 无 | 支持的运行时接入待办；`Abort` 收起提问；进程退出后提问失效 |
| 手动压缩 | 有 | 有 | 有 | 有 | 无 | `/compact` 只走已验证的宿主压缩路径（如 Codex 专用调用）；不支持时不伪装成功 |
| 原生斜杠命令 | 按能力 | 专用接口按能力 | 按能力 | 按能力及扩展 | 按能力 | 明确区分产品控件、运行时确实支持的命令和普通文本；记录真实结果 |
| 用量 | 有 | 有 | 有 | 有 | 部分 | 按运行时上报记录，未上报不补零 |
| 原生子任务 | 可归属 | 子会话 | 子会话 | 依赖扩展 | 不透明 | 有证据才显示明细，不登记为 Studio Subagent Join |
| 忙时输入 | 探测 | 探测 | 探测 | 探测 | 探测 | 仅已证实支持 steer 才提供当前回合插入，否则按 §5.2 排下一回合 |

注入的 `<system-reminder>`：在新开 NativeSession 的首条消息前，或上下文哈希（`last_context_hash`）变化时注入，存入 `injectedContext`。可用项为空的行省略：

```xml
<system-reminder>
You are working in a shared ChatSpace. A Session is a conversation tree bound to one Environment (a host machine) and one working directory (cwd). You are executing on one Thread (branch) of it.

Context:
- chat_space: <spaceName> (<spaceId>)
- session_id: <sessionId>
- thread_id: <threadId>
- environment: <envName> (<envId>, <os>/<arch>)
- cwd: <cwd>

You can run `kk-cli` in the shell. Run `kk-cli --help` or `kk-cli <command> --help` for usage.
- ChatSpace and history: `kk-cli space inspect`, `kk-cli session history`, `kk-cli session export`
- Environments in this ChatSpace: `kk-cli env list`, `kk-cli env cp`, `kk-cli env exec`
- MCP tools on this environment: `kk-cli mcp list`, `kk-cli mcp call <server>.<tool> key=value` (servers: <s1>, <s2>)
- Your plugins: `kk-cli plugin list`, `kk-cli plugin call <plugin>.<tool> key=value` (plugins: <p1>)
</system-reminder>
```

### 6.4 NativeSession 复用与交接

`local_thread_binding` 记录 Thread 最近使用的原生历史。旧执行已结算、历史仍可恢复且当前授权有效时，下列 8 项匹配才恢复同一原生历史（使用本回合的新进程和新句柄）：

```text
(thread_id, actor_user_id, agent_id, environment_id, cwd, runtime, config_fingerprint, last_head_entry_id)
```

`last_head_entry_id` 是上一回合结算对应的历史 head，和本次接纳新输入**之前**的 head 比较。指纹含生效 runtime/版本、模型、effort、`nativeAgent`、启动配置及相关配置版本。旧执行未结算不能藉交接绕过等待；§5.6 的显式放弃只允许新执行，不恢复旧绑定，也不提供退出证明。

| 场景 | 处理 |
| --- | --- |
| LocalAgent → BuiltinAgent | 按 §4.3 取可共享历史，重新生成当前指令，按 §6.2 回放 |
| BuiltinAgent → LocalAgent；换 Agent/Actor/配置；Branch/Fork；本来可恢复但原生历史已不可用 | 在允许开启新执行时新开 NativeSession。从接纳前历史切点取服务端可见投影，Daemon 写入 `<cwd>/.kk-studio/temp/<envId>/<entryId>/history.md`；`<handoff_context>` 给出确定性近几轮摘要及绝对路径，不调用模型。可用附件按 §7.6 授权后引用或显式物化，过期 Temp 列不可用；本轮新输入只投递一次 |

Builtin `task` 跨 Driver 委派依据冻结的父回合与具体 `agent_subagent` 边，不要求子 Agent 独立共享，也不允许借此直接选择子 Agent。子 Thread 继承 Actor、空间和 Environment/cwd，独立执行 ID、受管进程与 NativeSession，计入宿主配额。Stop 和撤权沿执行树级联，子结果通过原 Join 幂等交付一次。原生 CLI 内部子任务既不是平台 Join，也不取得平台委派资格。

### 6.5 插件内部提示任务

ComfyUI H3 等插件通过 `PluginPromptTasks` 调用 Agent 改写提示词。从已接受的父操作（例如 Canvas Function Run）确定 Actor；按 Actor 自己的插件配置冻结其本人、工具为空的 BuiltinAgent ID，不凭名字或调用方自报身份。任务无 Environment、不进入 ChatSpace 或待办，跳过所有宿主上下文；按父操作的授权和原 task ID 恢复、停止及幂等交付结果，不向管理员开放代处理。

## 7. kk-cli

### 7.1 形态与安装

`kk-cli` 是 Daemon 发行版的 Go 可执行文件（零 CGO），同时承担常驻 Daemon 与执行期短命令。同一主机可装多张卡片；每张卡片有独立的 OS 服务和受管程序 `~/.kk-studio/environments/<uuid>/lib/kk-cli`（Windows 为 `%USERPROFILE%\.kk-studio\environments\<uuid>\lib\kk-cli.exe`）。Environment 所有者从 Studio 复制安装命令，在目标主机执行，安装器完成绑定、发行版部署与服务启动。

### 7.2 绑定

复制安装命令时签发 30 分钟有效的一次性绑定码，库中只存 SHA-256 摘要与截止时间。命令通过 `KK_STUDIO_BIND_CODE` 将绑定码交给安装器，后者将码从环境中移除，只经 stdin 交给暂存的 `kk-cli daemon bind`。绑定通过验证服务端身份的 HTTPS 或受信回环 HTTP 兑换 `daemon.token`，并锚定 Studio Noise 公钥与连接 origin。token 写入本地私有文件，不进入 URL、命令行或日志。

重装先停止已有受管服务再重新绑定，兑换成功即作废旧注册凭据。受管更新只替换程序和服务定义，保留绑定。具体锁顺序与故障处理见[安装器契约](operations/environment-daemon.md#安装器契约)。

### 7.3 执行句柄

- Daemon 为每次执行签发 256 位随机执行句柄，通过环境变量 `KK_IPC_ADDR`（本机回环地址）与 `KK_EXECUTION_HANDLE` 注入子进程，并把 `kk-cli` 所在目录加到 `PATH` 最前。
- 句柄不可变绑定 `executionId/turnId`、冻结的会话 cwd 与允许的操作；Builtin `shell` 限一次 tool invocation，Local 限本回合受管进程；两者冻结同一组执行期操作（§7.4 全部子命令）。逻辑终态、撤权与放弃等待均使其失效，旧 bearer 不能延续为新执行身份，即使对应原生历史能恢复。
- Daemon 仅在执行活跃且授权有效时接受本机调用；转发时附执行身份，不转发 bearer。Studio 由执行记录解析 Actor、空间、会话与 Environment，再按 §4.2 验具体操作。普通终端、IDE 终端等无有效句柄的调用被拒；不承诺隔离同 OS 账号下的恶意进程。
- 运行时若通过 login shell 重排 `PATH`，按实测使用 PATH 或在 `<system-reminder>` 中给出绝对路径。

### 7.4 子命令

| 子命令 | 行为 |
| --- | --- |
| `space inspect` | 当前 ChatSpace、本会话的 Environment 与 `cwd`、分组 → 会话 → 公开分支的有界目录（按游标展开） |
| `session history [--thread <id>]` | 当前或指定同空间分支的已提交对话投影（§4.3），分页 |
| `session export [<session-id>]` | 固定开始时各分支的 head，按同一投影导出 Markdown 到 Temp，输出路径 |
| `env list` | 当前 ChatSpace 中 Actor 可用的 Environment 与在线状态 |
| `env cp --from <env> --to <env> <src> <dst>` | 跨环境复制普通文件，用绝对路径并验证两端资格。目标写 `.part`，校验实际大小和 SHA-256，默认原子不覆盖发布；源始终保留。目标按稳定 `operationId` 保存发布回执；丢回执查该操作，不重复发布；无法确认时报未知 |
| `env exec --env <env> --workdir <dir> -- <cmd...>` | 在目标 Environment 的绝对工作目录启动受管进程，按同一 `operationId` 回传输出和退出码；操作挂在发起执行的退出账本，远端不获跨环境委派句柄 |
| `mcp list [<server>]`、`mcp call <server>.<tool> ...` | 调用当前 Environment 配置的宿主 MCP（§7.5） |
| `plugin list [<plugin>]`、`plugin call <plugin>.<tool> ...` | 以 Actor 自己的 Plugin 执行（§7.5） |

`env` 只提供 `list`、`cp`、`exec`；当前宿主的读、改、搜索用 Agent 原有工具。`exec` 由目标 Daemon 接纳并以有界租约/硬截止时间监管；发起执行结束、撤权、停止或失联不再续租，目标在期限内尝试终止，保存可证实的退出回执供对账。未确认退出就报告未知；切线不重放已受理的命令。删源如有需要是另一次独立授权的操作，不属于 `cp`。

### 7.5 MCP 与 Plugin 的调用规范

两类命令使用同一套交互规则，参考 mcporter：

- **发现**：`list <name>` 输出 TypeScript 风格的函数签名与参数说明；可选参数多于 2 个时折叠，`--all-parameters` 展开。
- **传参**：支持 `key=value`、`--key value`、`--args '<json>'`、`--args -`（从 stdin 读 JSON）、`--key @path`（从文件读文本）。仅当参数 Schema 不是字符串时才把值转换为数字、布尔或 null。
- **结果**：文本直接输出；图片、音频、二进制与超长文本写入 Temp 并输出路径；失败输出结构化的 `{target, tool, issue}`。

宿主 MCP：Environment 所有者在 `daemon_config.mcpServers` 配置 stdio 或 HTTP server。Studio 保管秘密并经受保护通道下发，只写更新（`SecretUpdate`）；普通读取、导出和诊断均剔除秘密。Daemon 用官方 Go MCP SDK 建立并复用连接，Studio 不连接 MCP server。配置换代后旧连接只服务已在途的请求，到达期限、停止或退出时结算并释放。

Plugin：插件以 `PluginTool`（名称、说明、输入 Schema、执行函数）声明工具。`kk-cli plugin call` 经 Daemon 转到 Studio；按 `(ownerUserId,pluginId)` 为 Actor 按需租用有界实例，刷新、回调、在途任务与恢复还匹配配置代次。Canvas Function Run 用同一所有权规则，并保留 Canvas 自身的资源引用；外部提交结果未知时 Run 保持 `UNKNOWN`，由成员核查后收敛，不重复提交。文件参数由 `kk-cli` 上传经核验的原件，传操作范围内的 Blob 引用；消费前由上传者/操作持有，确定失败释放，结果未知短期保留并按原操作对账。正式会话结果由 Session retain 后按需物化到 Temp。BuiltinAgent 与 LocalAgent 都只通过 `kk-cli plugin` 使用插件工具；BuiltinAgent 需启用 `shell`。

### 7.6 Temp、正式附件与模型图片

**默认用户附件。** 图片和其它文件均由浏览器经 `file` 通道将原字节传到所选 Environment 的 `<cwd>/.kk-studio/temp/...`，中转不改变目的地。Daemon 先写 `.part`，按实际字节校验大小、SHA-256 和适用的媒体限制后原子发布，返回可对账的上传回执。浏览器不可信：回执由受信宿主发布并登记授权，绑定上传者、目标空间/会话放置、Environment/cwd 和受管条目（新建会话时绑定创建摘要 SHA-256(Actor ‖ 空间 ‖ 创建请求 `Idempotency-Key`)，由 Studio 计算）；发送事务复核并消费该回执，同时绑定实际创建或使用的 Session，不接收浏览器自报路径或 Blob ID 作为持有证明。相同发送重放只返回既有结果。消息默认只附受管路径/引用，不自动入 S3，也不因附图自动喂给模型。读取需要当前环境权限和有效条目；过期、被清理或宿主离线不保证历史下载。

**正式附件与实际持有。** 显式“保存到会话”或确有持有关系的产品正式附件才归档未缩放的原件（`blobs/<blobId>/original`）；可从仍有效且有权访问的 Temp 归档，不改变先传 Temp 的默认路径。正式会话附件用 `session_blob_ref` 持有，持有效会话授权可独立于 Daemon 在线状态下载。Canvas、Plugin 和模型实际需要持有的资源继续使用有明确持有关系的 Blob；只有最后一个持有释放后才异步清理。需要宿主使用正式资源时，按有效持有引用授权物化副本；不能以 Temp 引用去偷取对象存储中的同内容，也不因 Temp 丢失而自动重取过期文件。

**去重不授予权利。** 正式归档和新 Blob 上传必须由受信端收到并验证实际字节后才能物理去重、建立持有关系；只有能够核验本人当前持有边、且本次操作有权复用时才允许免传。全局 SHA-256、Blob ID、命中结果与曾经的空间权限都不是授权。共享会话附件按其授权引用下载，不自动成为个人资产。两位隔离用户不能凭同摘要/大小取得对方引用，各自真实提交相同字节仍只落一份对象；这是 §10 所列 2a 的独立硬门槛。

**图片档位。** Studio 在冻结每次 Builtin 模型调用时读取系统设置 `storageMedia.imageTier`，将档位写入模型请求和对应的 `TURN_START`。Builtin `read` 显式读宿主图片时向 Daemon 传递同一档位 `720P`、`1080P`（默认）或 `ORIGINAL`；缩放副本只在 Daemon 生成，`ORIGINAL` 不缩放，不改宿主原件和正式下载的字节。Harness 的能力调用一律携带所属回合冻结的档位，非 Harness 的直接调用使用当前系统档位；`fs.read` 缺档位或档位非法即失败。浏览器不预缩。Local 原生 `read` 由 runtime 自己处理，Studio 不统一控制档位。

**Temp 管理。** 导出、交接历史、MCP 与 Plugin 物化、大段命令输出同样用受管条目；位置在 `cwd` 下，供宿主工具或原生 CLI 按其工作区规则读取。Daemon 按发布时刻计 72 小时，每 30 分钟清理；每张 Environment 合计 2 GiB，计入 `.part` 和在途预留。只在无占用条目中先清过期、再按最早发布清理；活跃读/写和执行持有的条目即使过期也不抢删，到期后不接受新的普通读取租约；空间仍不足则拒绝写入。Daemon 按清单只处理自己创建、仍在对应 `cwd` 下的条目，不跟随越界链接、不清扫整个 `cwd`。首次创建目录时可独占创建 `.gitignore`（内容为 `*`），绝不覆盖用户已有文件；只读目录明确报不可写。归档后 Temp 仍走原有到期/占用规则。

### 7.7 配置同步与 Studio 出站

Config Sync 按当前用户导入、导出本人 Provider、Model/ModelGroup、Agent、Environment 与 Plugin 普通配置；导入在本人范围解析引用为目标 UUID，执行与交互配置相同的校验。只接受新格式，不复制他人共享授权、Daemon 绑定身份（包括 token 摘要）或 Studio 密钥。Provider、MCP、Plugin 凭据不进入配置文件；需凭据的目标在安全入口重新配置，系统设置仍由管理员单独管理。

开放普通用户配置前，由部署者为 **Studio 发出的连接**统一执行出站策略：Provider 探测和模型调用、服务端 Plugin 的校验和运行都以实际目的地及重定向为准；个人凭据只发往其获准的目标。部署可用网络隔离或统一地址策略，管理员可明确放行可信自托管内网 Provider/ComfyUI；个人配置和导入不能扩大边界。Daemon 自己访问宿主 MCP 使用其部署信任边界，不替代 Studio 的策略。

## 8. 通信

### 8.1 NotificationBus

接口定义在 common：

- `publish(topic, payload)`：在调用方事务中登记，提交后通知，回滚不发。载荷只含类型、ID 或版本等提示。
- `subscribe(topic, onMessage, onResync)`：连接重建或发现缺口时合并重复 resync，由订阅方回读权威状态；通知不承担可靠业务交付。

默认实现 `PostgresNotificationBus` 使用两条 LISTEN 连接，分别承载控制类 topic 与高频的 `harness_realtime`。`durable_work` 的通知载荷是 Work 类型，分发器按类型唤醒对应调度器（THREAD/TOOL/MODEL/LOCAL_TURN → Harness，CANVAS_RUN → Canvas，SCHEDULE → ChatSpace 定时调度）；重连时唤醒全部调度器。

### 8.2 MuxChannel

**端点**

| 连接 | 端点 | 认证 |
| --- | --- | --- |
| Client ↔ Studio | `/ws/client` | `LoginSession` Cookie 与精确同源校验 |
| Daemon ↔ Studio | `/ws/daemon` | IK 握手完成后，首个受保护的 Mux `AUTH` 帧携带 `REGISTER`（§8.3） |
| Client ↔ Daemon、Daemon ↔ Daemon | 经 Studio 转接两端的 `relay`；或经 WebRTC 直连 | Studio 分发当前公钥并签发短效单次票据，端到端 IK 后确认（§8.3） |

中转只泵送内层密文字节，内层 Mux 仅在两个端点运行；WebRTC 只替换承载。协议 profile 统一版本、定界和限制：使用可靠有序承载；记录先用大端无符号 16 位长度定界，长度不含前缀。在加密连接上，握手和注册完成后的每个 Mux 帧各占一条 Noise transport record（完整帧头在密文内）；浏览器到 Studio 的外层连接使用同样的帧与定界但无 Noise。WebSocket、可靠有序的 DataChannel 和内层 relay 都按此解析，relay 的 DATA 切片可跨记录边界。

**帧与流控。** 大端 12 字节头：`version(1) | type(1) | flags(1) | priority(1) | streamId(4) | length(4)`。原型 profile 的 DATA 上限为 16 KiB，实际发送尺寸计入长度前缀、头、16 字节认证开销与外层封装，并取承载协商上限以内的值；Noise 密文整条不超过 65,535 字节（仅计 Noise 时，帧载荷最多 65,507 字节）。16 KiB 不是网络不分片保证。应用消息可跨 DATA 片并独立定界和限长，不把 `control.proto` 的逻辑消息上限当作帧上限。

`streamId=0` 用于连接控制，发起端用奇数、响应端用偶数，连接内不重用。`OPEN` 携带类型及请求参数；按握手确认的可信身份、授权和当前路由验证，不能信任 OPEN 自报 scope。`OPEN_ACK` 才表示受理，拒绝用 `RST`；`FIN` 只半关闭发送方向，双方关闭后释放，`RST` 双向终止；`PING` 保活，`GOAWAY` 停止接纳新流。连接失效时关闭流，业务是否已经完成由各流的操作回执判定。

按消费归还 `WINDOW_UPDATE` 信用额；独立流窗口以 256 KiB 为原型起点，并限制并发流数、连接合计在途和缓冲预算。内外层均为控制帧保留容量及调度优先级，避免慢消费者或 relay 大流量挡住流控、关闭、心跳。具体预算由 1B 的慢端与嵌套负载测量收敛，协议冻结前明确三端共同的数值和状态转换。

**流类型**

| `streamType` | 所在连接 | 用途 | 载荷 |
| --- | --- | --- | --- |
| `events` | Client ↔ Studio | 订阅、快照、增量、`ide-use` | 现有 JSON 事件帧 |
| `control` | Daemon ↔ Studio | 注册后的心跳、配置、能力调用、IDE 控制、更新、Local 回合控制 | `control.proto` 目标 v6：探测能力、START/ATTACH（含状态对账）、ABORT、ANSWER、已验证的 STEER/COMPACT/原生命令控制；每条交互绑定目标 turn 与幂等请求 |
| `agent-turn` | Daemon ↔ Studio | 单个 Local 回合的事件流 | 回合、stream epoch、journal cursor 与运行时事件；独立的终态/退出回执 |
| `ide` | Daemon ↔ Studio | 一次 IDE HTTP 请求或 WebSocket 会话 | `OPEN` 带已授权视图、binding epoch；适配现有 HTTP 方法/路径/头与双向流，返回真实响应码和响应头（含 Range/206），明确 WS 升级成功/拒绝、半关和断开，不把传输 ACK 当成 HTTP/WS 成功 |
| `relay` | 任一 Studio 连接 | 承载端到端的内层 MuxChannel | 内层密文字节流 |
| `file`、`exec` | 内层点对点连接 | 浏览器附件上传/下载和 Daemon 间文件复制；远程执行限 Daemon 间 | 操作协议负责稳定 ID、偏移/摘要、发布或退出与结果查询；信令和 Mux 不代办业务重试 |

Daemon 访问对象存储仍用预签名 URL 直连，不经过 MuxChannel。

### 8.3 Noise 加密

Daemon 参与的连接固定使用 `Noise_IK_25519_ChaChaPoly_SHA256`。Client ↔ Studio 不使用 Noise，页面脚本、REST、登录 Cookie 与 WebSocket 的安全性依赖部署的 TLS 或受信网络。

- **Daemon 注册**：Daemon 为发起端，以绑定时锚定的 Studio 静态公钥完成 IK。握手首包不改路由、公钥或消费业务许可。握手后，发起方的首个受保护帧是携带 `REGISTER(environmentId, daemonInstanceId, daemon.token)` 的 Mux `AUTH`。Studio 校验 token 和实际握手公钥，按本次握手关联的当前租约/代次原子登记实例和公钥后才回 `AUTH_ACK`，否则以 `UNAUTHORIZED` 关闭。CAS 必须匹配当前状态；已被更新的代次、未授权接管仍有效租约的连接均不得变更在线记录。`AUTH_ACK` 后 Daemon 打开唯一的 `control` 流，连接 READY 后才受理业务流。
- **点对点确认**：浏览器（每标签页一个内存密钥对）或发起 Daemon 用 Studio 授权分发的对端当前公钥建立 IK。Studio 签发短效单次票据，绑定双方公钥、实例/路由代次、用户或原执行、空间及准许操作；发起方以首个受保护的 Mux `AUTH` 帧提交票据，对端验证并消费后才回 `AUTH_ACK`，之后按可信授权验证每次开流，§5.5 的复核期限同样适用。
- **保管与轮换**：Studio 静态私钥存 `system_setting.mux_static_key`，集群共用；保护数据库备份，不通过设置 API 或配置同步读写。Daemon 静态密钥每次进程启动在内存生成，重启更新代次；token 丢失或 Studio 静态密钥轮换后重新绑定。
- **实现门槛**：优先验证维护状态、许可证和跨端适用性合格的完整 Noise 实现，浏览器路径须支持非安全上下文。具备原语不代表实现 IK，也不预设手写；如确无可用实现，单列状态机成本与安全复核。用独立 Noise 向量和跨端互操作同时核验，不只用同一实现生成的 golden。

### 8.4 中转跳数

- 中转最多经过一次节点间转发：发起端所在节点 → 对端所在节点 → 对端。
- 公网端点与节点间内部端点分开。内部端点只查本机连接表，并校验 HMAC 签名中的 `targetNodeId` 等于本节点；目标不在本机时返回 `409 NOT_OWNER`，不再转发。
- Daemon 不为其他 Daemon 转发。票据绑定目标路由代次，代次变化后旧票据失效；仅对确认尚未受理的 OPEN 因节点漂移重新定位一次（Studio 返回 `TARGET_RELOCATED`，客户端重签一次）；WebRTC 信令失败可回落中转，已受理的 `file/exec` 切线按原操作 ID 查状态，不自动重发命令或发布。

### 8.5 部署模式

| 部署 | Client ↔ Studio | 工作台与 IDE |
| --- | --- | --- |
| 可信 `https://` | `wss://` | 工作台与 IDE；浏览器支持时可用依赖安全上下文的功能 |
| 浏览器本机 `http://localhost` | `ws://` | 同上，按本机安全上下文验证 |
| 受信局域网 `http://<IP>` | `ws://`，仅依赖受信网络 | 基本工作台及实测可用的核心 IDE；依赖 Service Worker 的扩展 Webview 等功能不可用，提示可信 HTTPS 或浏览器本机 localhost |

Daemon 段使用 Noise 不会把浏览器源变成安全上下文。局域网工作台的发送与上传不依赖 `crypto.randomUUID` 或 `crypto.subtle` 必然可用，复用 UUID 兼容入口并提供非安全上下文可用的文件散列路径（宿主仍验证实际字节）。RTC 不可用时沿用中转；在真实非 loopback origin 验证发送、上传、刷新、复制和后台恢复，并与 HTTPS/localhost 分开报告。

### 8.6 IDE

浏览器 → Studio 同源网关 `/ide/<environmentId>/<viewId>/...` → Daemon 所在节点 → `MuxStream(ide)` → Daemon → 本机 code-server。保留网关认证、bootstrap 票据与 Cookie；所有部署模式使用这一个 HTTP/WS 数据面。授权除视图外须实时验证环境使用资格（§4.2、§5.5）。

持有环境路由的一端按用户＋view 原子裁决活动文档连接及 `binding epoch`；请求和在途流必须属于当前绑定，旧 epoch 不可接管。当前物理连接凭精确的旧 epoch 恢复自身窗口并生成新 epoch；其他连接在原授权有效期内收到 409 `VIEW_IN_USE`。刷新换连接只在旧绑定已权威释放或失效后重新绑定；复制、重叠刷新或恢复遇冲突时创建新视图身份或明确等待，不能凭旧标签沉默接管。BroadcastChannel 只在新文档启动时识别复制的标签页，不裁决互斥；不依赖 Web Locks。视图冻结打开时的 Chat Space 作用域，Studio 续期和撤权均按该作用域复核。前端权限复核期间只遮罩并禁止交互，不因切标签卸载 iframe；确定失权后卸载，保护流到期未获确认即停。受管视图租约到期回收后，未保存的草稿留在宿主，由宿主操作者用[受管程序的 `ide-recovery export`](operations/environment-daemon.md#本地-ide-草稿恢复) 取回，不自动回放到新视图。

### 8.7 订阅

`events` 流按 ChatSpace 与执行根去重复用订阅。订阅建立时先登记并缓冲变化，再发带游标的基线；之后发经过权限投影的节点增删移、摘要与忙闲增量，正常编辑不重新读整树。刷新或切回 Thread 重建相应订阅。短断线在有界窗口按游标补发；不能证明连续时对该范围合并一次快照。每次续期/重连复核当前授权，撤权作废相关在途响应与排队推送。

## 9. Schema

### 9.1 目标表清单（50 张）

| 区域 | 表 | 归属模块 |
| --- | --- | --- |
| 1 存储（4） | `storage_blob`、`storage_upload`、`storage_image_model_view`、`storage_object_cleanup` | platform/storage |
| 2 平台内核（18） | `studio_user`、`login_session`、`environment`、`environment_connection`、`cluster_node`、`system_setting`、`harness_session`、`harness_entry`、`harness_thread`、`realtime_subscription`、`harness_thread_command`、`harness_tool_invocation`、`harness_thread_join`、`harness_thread_stop_receipt`、`harness_execution_exit`、`harness_env_operation_exit`、`session_blob_ref`、`session_temp_archive` | platform（account、environment、cluster、settings、harness、storage） |
| 调度（1） | `durable_work` | work |
| 3 个人目录与插件（9） | `provider`、`model`、`model_group_member`、`model_group_cooldown`、`agent`、`agent_subagent`、`plugin_configuration`、`plugin_credential`、`plugin_auth_attempt` | platform（catalog、pluginhost） |
| 4 Driver 私有（3） | `builtin_model_invocation`、`local_thread_binding`、`local_turn_execution` | platform/harness（builtin、local） |
| 5 产品（15） | `canvas_document`、`canvas_group`、`canvas_node`、`canvas_resource`、`canvas_function_run`、`canvas_function_resource_pin`、`canvas_command_dedup`；`chat_space`、`chat_space_member`、`chat_space_environment`、`chat_space_agent`、`chat_space_group`、`chat_space_item`、`chat_space_schedule`、`chat_space_schedule_run` | apps/canvas、apps/chat-space |

### 9.2 相对现行 V1（46 张）的变化

| 变化 | 表 |
| --- | --- |
| 删除（4） | 平台 Skill 及其 Git 来源、平台 MCP 服务及其工具表 |
| 重写替换（6 → 6） | `workspace` → `chat_space`；`workspace_member` → `chat_space_member`；`workspace_folder` → `chat_space_group`；`workspace_resource` → `chat_space_item`；`workspace_schedule` → `chat_space_schedule`；`workspace_schedule_run` → `chat_space_schedule_run` |
| 新增（8） | `chat_space_environment`、`chat_space_agent`、`model_group_member`、`agent_subagent`、`local_thread_binding`、`local_turn_execution`、`session_temp_archive`、`harness_env_operation_exit` |
| 沿用表名 | 其余表按 §9.3 与相应运行契约调整；`harness_entry` 使用新载荷编码 |

`46 − 4 + 8 = 50` 是设计目标，六张替换不改变数量。以空 PostgreSQL 上的 DDL、seed 和约束探针为准，不以表数当作 V1 验收。

### 9.3 关键约束

同所有者的目录引用使用复合候选键和复合外键；共享行验证**分享者是资产主人**，不禁止按产品授权跨人使用。DDL 探针既拒绝冒用所有者、跨空间错配和非法成员，也接受合法借用、同模型不同 variant、同级重排与根级空父。

| 表 | 关键列与约束 |
| --- | --- |
| `studio_user` | 删除无写入路径的 `profile` |
| `provider` | `id` UUID、`owner_user_id`、`name`；`UNIQUE(owner_user_id, name_key)`、`UNIQUE(owner_user_id, id)`；个人资产的 `owner_user_id` 均非空并引用 `studio_user` |
| `model` | `id`、`owner_user_id`、`kind`（`MODEL`/`GROUP`）、`provider_id`；有 `UNIQUE(owner_user_id, name_key)`、`UNIQUE(owner_user_id, id)` 和供成员外键使用的 `UNIQUE(owner_user_id, id, kind)`；仅 `MODEL` 要求非空 Provider，`GROUP` 的 Provider 为空；`(owner_user_id, provider_id) → provider(owner_user_id, id)` RESTRICT |
| `model_group_member` | `PK(group_model_id, position)`；`variant` 非空且规范化，`UNIQUE(group_model_id, member_model_id, variant)`；组端和成员端分别以固定 `GROUP`、`MODEL` 判别值及同一 `owner_user_id` 复合引用 `model(owner_user_id, id, kind)`。Catalog 在目录事务内校验 variant 属于所引用模型的生效配置 |
| `model_group_cooldown` | `(group_model_id, member_model_id, variant)` 为键并外键引用实际成员（删除成员级联删除）；保留 `group_version`，只用与当前组配置版本相同的冷却 |
| `agent` | `id`、`owner_user_id`、`name`、`driver`（`builtin`/`local`）、`default_model_id`、`system_prompt`、`config`、`archived_at`、`version`；`UNIQUE(owner_user_id, name_key)`、`UNIQUE(owner_user_id, id)`；`builtin` 必须有 `default_model_id`，`local` 的 `default_model_id` 与 `system_prompt` 必须为空；`(owner_user_id, default_model_id) → model(owner_user_id, id)` RESTRICT |
| `agent_subagent` | `PK(agent_id, subagent_id)`；两端以 `(owner_user_id, …)` 引用 `agent(owner_user_id, id)`；不能引用自身 |
| `environment` | `id`、`owner_user_id`、`name`、`note`、`daemon_config`（含 `mcpServers`、`builtinAgentsMdPath`、`localAgent`、`proxyUrl` 等）、`registration_token_hash`、`bind_code_hash`/`bind_code_expires_at`、`archived_at`、`version`；`UNIQUE(owner_user_id, name_key)`、`UNIQUE(owner_user_id, id)`；被会话或定时目标引用时只能归档（断开连接、作废令牌、删除共享行），清除引用后才能删除 |
| `environment_connection` | `daemon_public_key` 与实例/路由代次同一次登记，基于连接租约原子更新；只有 READY 的当前实例可供路由 |
| `system_setting` | 新增 `mux_static_key`（不经设置 API 读写）；新增设置项 `mux.stunUrls`：默认 Cloudflare 公共 STUN，空列表表示不使用公网 STUN；只在建立或重建 WebRTC 连接时读取，不打断健康连接 |
| `plugin_*` | 加入 `owner_user_id`，主键扩展为 `(owner_user_id, plugin_id)`（认证尝试同理） |
| `harness_thread_command` | 新增 `submitted_by`，记录命令意图、目标身份与接受回执；命令类型删除 `SET_ENVIRONMENT` |
| `storage_upload` 与 `storage_blob` | 按类型区分 Temp 回执与正式 Blob 上传；Temp 绑定上传者、目标范围、受管条目标识和期限，无 `blob_id`，在发送接受事务消费；新建会话的回执以 `create_request_hash` 保存创建绑定摘要（§7.6），不同于 `chat_space_item` 的完整创建请求摘要。正式上传只有经内容校验或当前有效持有证明才进 READY。Blob 保持按摘要/大小去重，不存储 ZIP 归档索引，不增加 Blob 全局 owner |
| `storage_image_model_view` | 保留为实际持有的正式模型图片资源记录；派生键仅支持 `720P`、`1080P`，`ORIGINAL` 复用原件；Temp 宿主 `read` 不通过此表自动归档 |
| `canvas_function_run` | `actor_user_id` 非空并引用 `studio_user`，从已接受的操作确定 |
| `chat_space` | `id`、`title`、`default_for_user_id`（唯一，引用 `studio_user`）、`archived_at`、`version`、`tree_version`；默认空间不能归档 |
| `chat_space_member` | `PK(chat_space_id, user_id)`、`role`（`OWNER`/`MEMBER`）；反向索引 `(user_id, chat_space_id)` |
| `chat_space_environment` | `PK(chat_space_id, environment_id)`、`shared_by_user_id`；`(chat_space_id, shared_by_user_id) → chat_space_member` ON DELETE CASCADE；`(shared_by_user_id, environment_id) → environment(owner_user_id, id)` |
| `chat_space_agent` | 与上表相同的结构，引用 `agent(owner_user_id, id)` |
| `chat_space_group` | `UNIQUE(chat_space_id, id)` 与同空间复合自引用；`(chat_space_id, parent_id, position)` `UNIQUE NULLS NOT DISTINCT`、可延迟；空间锁内验无环 |
| `chat_space_item` | `id` 为 `coalesce(harness_session_id, canvas_id)` 存储生成列、主键；`harness_session_id` 与 `canvas_id` 各自唯一、恰有其一；`UNIQUE(chat_space_id, harness_session_id)` 供定时目标引用。会话行 `environment_id`、`cwd` 非空，Environment 外键 `ON DELETE RESTRICT`；Canvas 行两者均为空。`(chat_space_id, group_id)` 引用同空间分组；`(chat_space_id, group_id, position)` `UNIQUE NULLS NOT DISTINCT`、可延迟。保留 `created_by_user_id` 与创建请求摘要 |
| `chat_space_schedule` | 创建者 `owner_user_id` 引用 `studio_user`，不引用成员行以保留移除后的暂停任务。`NEW_SESSION` 必填 Environment/cwd 与 Agent，不含源 Session/Thread，可指定同空间分组（不指定为根）；`CONTINUE`/`BRANCH` 必填 Session/Thread 与 Agent，使用源会话绑定，不另指定 Environment/cwd 或分组。Environment 与 Agent 各引用资产 ID；`(chat_space_id, group_id)` 引用分组，`(chat_space_id, harness_session_id)` 引用会话放置，`(harness_session_id, thread_id)` 引用 `harness_thread(session_id, id)`；业务准入验执行根与实时授权。启用项按创建者及所依赖资产/空间可定位并暂停 |
| `local_thread_binding` | `thread_id` 主键且外键随 Thread 删除，8 个复用因子、`native_session_id`、`last_context_hash` |
| `local_turn_execution` | `id` 为稳定 `turnId`；`(thread_id, turn_start_entry_id)` 复合唯一；用 `session_id` 与 Thread ID、Entry ID 分别复合引用 `harness_thread(session_id, id)`、`harness_entry(session_id, id)`，确保起止 Entry 同 Session；冻结计划、原宿主/路由代次、原生会话 ID、stream epoch、event cursor 与逻辑终态分列记录，对应 `durable_work('LOCAL_TURN', id)` |
| `harness_execution_exit` | 按具体 `execution_id` 记账并以 `turn_start_entry_id` 关联所属回合；种类为 `DRIVER`、`TOOL`、`LOCAL_TURN`、`REMOTE`，跨环境操作以 `REMOTE` 挂在发起执行（Builtin `shell` 的 `TOOL` 或 Local 的 `LOCAL_TURN`）下；退出回执、未启动证明与放弃等待（`abandoned_at`）分开；撤权审计独立记 `access_revoked_at` 与 `reason = ACCESS_REVOKED`，不改变退出证据状态；不以 Work 或 TURN_END 替代 |

根级分组和内容都以 `NULL` 表示父级，各自唯一排序。目录渲染同级先列分组，再列会话与 Canvas；各段独立排序，不将两张表的唯一约束误当作跨表混排约束。

```mermaid
erDiagram
    studio_user ||--o{ provider : owns
    studio_user ||--o{ model : owns
    provider ||--o{ model : "same owner"
    model ||--o{ model_group_member : "group/member, same owner"
    studio_user ||--o{ agent : owns
    model ||--o{ agent : "default model, same owner"
    agent ||--o{ agent_subagent : "same owner"
    studio_user ||--o{ environment : owns
    environment ||--o| environment_connection : "lease + daemon key"
    chat_space ||--o{ chat_space_member : has
    studio_user ||--o{ chat_space_member : joins
    chat_space_member ||--o{ chat_space_environment : "shares own"
    chat_space_member ||--o{ chat_space_agent : "shares own"
    chat_space ||--o{ chat_space_group : tree
    chat_space_group ||--o{ chat_space_item : ordered
    chat_space_item |o--|| harness_session : "session item"
    chat_space_item |o--|| canvas_document : "canvas item"
    harness_session ||--o{ harness_thread : has
    harness_thread ||--o| local_thread_binding : NativeSession
    harness_thread ||--o{ local_turn_execution : "LocalAgent turns"
```

## 10. 放行门禁

切片、依赖与验收见 [完整重构执行计划](architecture-refactor-execution.md)。下列门禁不由文档通过或表数代替，也不授权操作现有部署、共享数据库或发布资产。

- **契约冻结**：撤权竞争与失通知收敛、1A 的执行身份/重挂/真实退出、1B 的 IK 确认注册与三端有界互操作均须以隔离验证举证。相关 P0、原型及对应约束探针通过后才冻结 V1/公开协议、进入生产实现路径；V1 用空库 DDL 和 seed 验证。code-server 分支构建、受管视图回归与各平台实际归档的 `bundledNode` 单独验收，不用开发 Node 代替。
- **2a 独立硬门槛**：必须同时证明跨用户不能靠去重命中取得持有权、真实提交同字节仍物理去重。它不后移到 Temp/Plugin 全量交付；若已有不互信用户共用部署，独立安排修复。各后续切片只在必要能力已接通后验收，例如双 Driver 交接前先有可见投影和最小 Temp/附件能力。
- **单线切换与发布**：各入口接通即退役对应旧 Workspace/默认选择、平台 Skill/MCP 入口、旧 H2 隧道和 `/ws/events` 的生产接线，同步 POM、表归属、V1/seed、生成契约、真实前端、安装更新、E2E inventory 与文档；不发布半套基线。全功能联调完成后才发布 code-server 新 tag，核验发行归档、包内 Node 和 SHA256 后再更新 Daemon manifest。随后按仓库版本与 CI 规则发布对应 Daemon，并核验 Release 资产与 SHA256。

## 11. 风险与限制

| 风险 | 影响 | 处理 |
| --- | --- | --- |
| Environment 没有沙箱 | 共享后成员的 Agent 以该 OS 账号运行，能访问其全部文件与原生 CLI 登录 | 产品明确共享语义（§4.4）；私人电脑默认不共享；隔离需求用独立账号或容器 |
| 共享 BuiltinAgent 消耗所有者额度 | 成员使用会计入所有者的 Provider 账单 | 共享时明确提示；用量按 Actor 记录可查 |
| LocalAgent 能力不一致 | 无 Studio 按次审批；提问、压缩、steer 和子任务可见性取决于版本及扩展 | 控件按已验证的能力展示，退出后提问失效 |
| 局域网纯 HTTP | 浏览器段未加密，且不具备安全上下文的所有能力 | 公网必须 TLS；LAN 只在受信网络提供基本工作台与实测核心 IDE，Webview 使用可信 HTTPS 或本机 localhost（§8.5） |
| 插件按 User 实例化 | 用户多时内存与后台刷新增加 | 按需创建、有界缓存、空闲回收，只为有凭据的用户刷新 |
| 依赖外部 CLI 与 OAR 版本 | 上游协议变化导致适配失效 | `LocalRuntimeHost` 隔离实现；固定 OAR 版本并用原型 A 的用例做升级回归 |

## 12. 待原型核验

- **宿主基线与 1A**：各平台归档实际 Node 版本，是否须单独打包 Node 24；五个锁定版本在真实 `cwd` 的历史恢复、`nativeAgent`、Pi 扩展、PATH、控件到原生操作映射与可监管的进程范围。测 START 回执丢失、Worker 换节点与宿主换代，确定 journal 恢复窗口、正文保留上限和可取退出证据的边界。
- **通道 1B**：完整 Noise 实现在三端（包括非安全上下文）的适用性；独立向量、最大合法记录、嵌套流中断和真实 IDE HTTP/WS 互操作。实测慢消费者下的连接/流容量及控制延迟预算，再冻结数值与状态机。
- **浏览器与切线**：真实非 loopback HTTP 下可用的核心 IDE 能力、发消息/上传路径、冻结标签恢复后的 epoch 裁决，以及各支持浏览器的 RTC 可用性和回落行为；与可信 HTTPS 和 localhost 分别记录。
