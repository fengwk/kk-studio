# Agent 工作站完整重构执行计划

**交付的是可安装、可协作、可恢复、已发布的工作站，不是原型。** [整体架构](architecture-refactor.md)定义产品和协议；本文定义谁写哪一块、哪些可以同时做、用什么证据放行。批准前只做规划。批准后由一名主 Agent 负责两个仓库的集成，活跃 Agent 总数不超过 **30**（含主控、开发、审查、验证）。阶段之间不等最慢的无关任务；安全门槛、真实互操作、发布顺序不能因并行而省掉。

## 一眼看全程

| 门槛 | 用户最后能得到什么 | 放行条件 |
| --- | --- | --- |
| G0 基线 | 一组固定源码、测试宿主、不会覆盖他人工作的分支 | 两仓基线、修改归属、测试资源、版本和授权已登记；尚不发布 |
| G1 可实现性 | 在冻结 V1 和公开协议前知道授权、进程、通道确实可做 | PostgreSQL 并发/约束探针、五个真实 CLI、本机执行句柄、三端 Noise/Mux、真实 IDE 请求、NAS 非安全源对照；原型不是生产接线 |
| G2a 首个纵向功能 | 两个用户用各自或获准共享的资产，在新空间完成一次 Builtin 发送 | 唯一 V1、真实前后端、跨人授权/撤权、空闲 CAS、附件免传不授予权利；三个历史草稿或两个 API 不算完成 |
| G2b 双 Driver | 同一分支可接班；Builtin 能委派 Local 并安全收尾 | 已接通目标 Temp、可见历史、原生恢复、退出账本；丢回执不重复投递，私有提示不随接班转移 |
| G3 全功能联调 | IDE、Canvas、四插件、定时、工具、跨环境、配置同步、工作台全走新路径 | 直连与强制中转、撤权与失联、非 localhost 浏览器、两个 Daemon 与多 Studio 节点、发行候选安装都通过；退役旧入口 |
| G4 正式交付 | 可下载且校验通过的两个新 Release，以及与主仓提交对应的 Studio 镜像 | 先 code-server，后 manifest、主仓全量 CI 和 Daemon tag；五平台核对归档和 SHA256。没有授权的共享数据库或现有部署不动 |

最短依赖链是 **基线 → 权限/数据、执行、传输三条契约通过 → 身份与两类 Driver → 真实宿主、工作台与网络联调 → 不可变发行物**。code-server 分支修复和候选包构建从第一天并行，与主仓功能汇合在 IDE 验收，**不等于提前打 tag**。

## 产品边界

- ChatSpace 持有成员、目录、内容放置和定时；Agent 与 Environment 都属于个人，都可以显式共享。会话固定环境与绝对 `cwd`。`/agent` 只改本地草稿；提交时校验所选 Agent、环境、操作者和分支 head。同会话不同执行根可并行。
- Harness 持有命令、追加历史、Thread、Join 与退出证据，不解释成员权限。Builtin 使用配置所有者的模型，Plugin 使用 Actor 的凭据；Local 使用宿主原生 CLI。机器工作方法从已装 Skill 读取，MCP 在宿主连接。Canvas、四个构建期插件和通用 Storage/Work 均保留。
- **附件原件先到目标环境，模型需要时才读。** 默认发送图片或文件时，浏览器把原字节送到所选环境 `cwd` 下的受管 Temp；送达回执绑定人、空间、会话/创建请求和环境。消息记录引用，不自动入 S3 或自动把图片给模型。Builtin `read` 由 Daemon 生成 720P、1080P（默认）或 ORIGINAL 的模型输入，不改原件。Local 原生读工具按运行时事实，不承诺相同缩放。只有显式保存到会话或已持有的正式资源才保证宿主离线仍能下载；临时文件到期后历史显示不可用。
- 跨环境命令仅 `env list/cp/exec`。`cp` 不删源，丢回执查询同一操作；`exec` 验目标与绝对目录、终止/断线按真实退出结算。宿主内的读、改、查找沿用原有工具。浏览器 IDE 使用[独立 IDE origin 的受管网关](modules/ide.md)；普通 LAN HTTP 支持核心工作台，完整 Webview 需要可信 HTTPS 或浏览器本机 localhost。

## 调度方式

30 是上限，不是必须凑足的固定人数。默认配置为 **1 名主控＋最多 23 名并行交付者＋最多 6 名独立审查/验证者**，空闲名额可互换。每个下表任务行可以由多位交付者分开承接其列出的互斥子任务，仍计入同一个上限。首批可同时启动 C0、A1、B1、D1、W1、S1、L1；A1 内按五种 runtime、B1 在同一试验 profile 下按三种语言、D1 内按互不相交的探针再拆。功能阶段依赖一满足就派发，不为了等一轮“整批完成”而空转。受机器内存、可用 runner、模型预算或写冲突限制时减少并发，不让 30 个构建争抢同一台机器。

主控在两个仓各设独立集成 worktree；每名写入者独占自己的 worktree、目录范围、测试端口、Compose 项目、临时凭据与数据。任务内同时交付实现、对应测试、文档和退役项。主控维护集成记录：任务 ID、基准 SHA、负责人/可续接会话、在用资源、依赖、交付 SHA、复核人、命令/结果与下一步。状态分别记为待执行、进行中、已验证、已集成、被阻塞；本地记录保存在集成 workspace 的 `NOTES.md`，报告/附件另存，不以聊天历史或系统临时目录作唯一恢复依据。中断恢复先核对实际 Git、CI 与发行资产，再从最后已验证的提交继续。

**单写者接口**：主控负责聚合 POM、仓库版本、公共接口签名、组合根最终接线和架构白名单；D1 负责人独占唯一 V1、seed 与其探针；B1 协议负责人独占 Mux profile、golden 和控制 proto；各语言实现只消费它们。前端分空间、对话附件、设置、IDE/Canvas 写入，各自不改总路由/公共导出。测试可并行写独立 case，矩阵注册与共享 fixture 由集成人统一更新。[生成链](../scripts/dev/verify/generated-contracts/README.md)从控制器/mapper 生成 TS、从 proto 生成 Go、从 Java classpath 同步能力 Schema；每次契约变动由一人重生，绝不手改生成物、并建第二套 DTO 或合并两份 V1。依赖变更先提交接口和样例，再同步上下游；有碰撞的文件转交单写者，不用最后一次覆盖取胜。

## 可直接派发的任务图

“前置”是取得**可用于集成的产物**的最小条件。G1 以前可以在隔离分支制作探针、fixture、界面或协议实现，不能据猜测把试验方案合入发布线；G1 通过后把验证过的实现纳入对应生产任务或删除，不留第二个后端。任务可在自身依赖齐备时先行验证；G2a/G2b/G3 是最终纵向放行点，不是所有人的开工屏障。

| ID | 前置 | 独占交付范围 | 完成证据 |
| --- | --- | --- | --- |
| C0 | G0 | code-server 独立仓；修复首次配置快照测试的观察对象，保留原有时序与工作区内容断言。验证受管多视图、分支构建与候选归档；暂不发 tag | Linux 两架构原 5 个快照用例全过、无跳过；五平台分支 CI、source metadata、实际运行包内 Node。开发 Node 可先做 A1，不能代替包验收 |
| A1 | G0 | OAR 固定版本、许可证与 Node 依赖；共用 `LocalRuntimeHost` 探针，五条线分别核 claude、codex、opencode v2、pi、antigravity（可执行名 `agy`） | 每个 runtime 有真实 cwd、版本、一次输入、流/终态、Stop、`kk-cli` 和恢复证据；逐项记录 nativeAgent、PATH、提问、压缩、steer、Pi 扩展与不支持项；回合一进程、旧句柄不复活，宿主换代不盲目重发 |
| B1 | G0 | 一位协议负责人给同一 profile/独立向量；Java、Go、浏览器 TS 各自实现，第四条线做跨端/嵌套中转和实际 code-server HTTP/WS 适配探针 | Noise IK 后 REGISTER 才登记路由；无有效连接授权或目标实例代次不匹配时拒绝；16 KiB DATA、协商更小上限、半关闭、控制开销、连接总预算、慢端中转、Range/206、WS 升级失败。锁定实测内存/并发/控制延迟预算；不自制密码原语 |
| D1 | G0 | 空 PostgreSQL 17 目标 DDL、正负约束/锁图探针；按[目标表](architecture-refactor.md#93-关键约束)逐项记录归属与删除策略，推导可执行接口 | 空库 Flyway+seed 成功；同 owner FK、ModelGroup variant、合法借用、错配拒绝、排序、并发撤权/Stop/定时、有引用资源不能删。G1 后才将候选替换为唯一生产 V1 |
| W1 | G0 | Work、`NotificationBus`、LISTEN 重连、路由租约；Harness/Canvas/Schedule 分发端口和独立测试 | 事务回滚不发；按类型仅唤醒对应调度器，重连唤醒所有装配者；旧 owner 不能结算新 claim。队列只有 `work` 写 |
| S1 | G0 | Storage 授权、安全去重、Session/Canvas 持有、归档与清理；现有入口先修后用，独立于 Temp 开发 | A-05：互不授权的两个用户无法通过全局去重取得他人引用，真实提交相同字节仍物理去重；grant/retain/release 均有事务测试。2a 硬门槛 |
| L1 | G0 | 隔离 LAN 浏览器能力探针。NAS 上仅临时非特权容器、目标私网端口、受限内存/tmpfs、无宿主目录或 Docker socket 挂载；客户端用非 loopback HTTP 原点 | 分开记录 WS、双 tab、Web Crypto/Web Locks/SW、真实 RTC candidate pair 或明确不支持；合成原件到 Temp、读时缩图及摘要。端口/容器撤除并复核。探针不是生产 IDE/Mux 验收 |
| P1 | D1 接口；G1 后接线 | 账号/个人目录（Provider、Model、组、Agent）、环境所有权、共享准入 SPI、出站与密钥策略；身份服务和 UI 使用不同投影 | 同名不同人、普通用户不能借配置触及未获准服务、管理员无内容特权、私有字段不经 API/WS 泄露；共享模型计费归 owner |
| P2 | D1、P1 接口 | ChatSpace、默认空间、OWNER/MEMBER、共享边、目录放置/排序/归档、环境＋cwd 与权威授权查询；实现 SPI 不向下层开放表 | 首次并发进入只有一个默认空间，不能移除最后 OWNER；共享只限本人资产；不共享宿主也可整理内容；作用域/版本不匹配不改任何事实 |
| H1 | D1、W1、A1 身份契约 | Harness kernel 与 PostgreSQL 适配：窄 DriverCommit，多存储注册、Typed Entry、忙闲/Actor、精确幂等、深删、Join/Stop/退出、共用可见历史 | 两标签相同空闲 head 抢发只有一个成功；忙时不误作新回合；换 Actor 不继承 YOLO；不同 Driver 历史和多分支均能正确投影与清理 |
| H2 | H1 接口、P1、P2 | Builtin 与平台适配、模型组冷却、`shell` 和内置读改查/LSP、`agent.context`、审批和 Subagent；宿主上下文锁外取、锁内复核；内核无网络 I/O | 新空间真实 Builtin 完成一轮；组冷却同物理事务，不下钻公共事务类型；宿主 Skill/规则按 cwd 生效；私有 SYSTEM 不出现在他人历史、预览、导出或 Fork |
| N1 | A1、B1、W1 | `kk-cli daemon bind/start`、Go 监管与私有 IPC、一卡一实例、v6 控制/注册、进程监管、Node/OAR bridge；安装/服务接线由发行任务消费 | 安装码单次兑换、可信绑定、重连围栏、更新/退出握手；无句柄普通终端被拒。新进程可恢复相同获准历史；过期句柄与路由无效 |
| N2 | A1、H1、N1 接口 | 新建 Harness 的 LocalAgent Driver 模块、`LOCAL_TURN` Worker、私有绑定/冻结计划、Daemon journal 与回执对账；N1 写进程/IPC，N2 写回合持久协议及实现 | START 已受理丢 ACK、Worker 换节点、宿主换代、提问时中断；不能证明未启动则不重投。Entry 与 cursor 同事务；逻辑回合结束不伪造进程退出 |
| T1 | B1、N1、P1/P2 授权接口 | 生产 `/ws/client`、`/ws/daemon`、三端 Mux 注册与 relay、内部单跳、WebRTC 信令/传输。Java 端、Go 端、浏览器端独占各自目录；Studio 以 connection grant 和按流范围的 grant 授权。 | Browser↔Daemon、Daemon↔Daemon 两者均跑生产直连与强制中转；拒绝错 scope、旧 epoch，线路漂移按相同操作 ID 对账。IDE 的 HTTP 请求走 `ide-http`，浏览器数据走端到端 `ide-data` |
| T2 | T1 流接口、P2、S1 | 宿主 Temp、浏览器文件收发协议与回执、显式归档、图片 `read`；服务端授权和字节核验，前端 Composer 对接由 F2 写 | .part 不中途发布；新会话也能先上传；回执不可跨人/空间/目录/请求复用；过期不可读、在用不删。原件摘要不变，Daemon 返回所选档位的图，发送时没有二进制模型输入 |
| T3 | T1、N1、N2 操作身份 | `kk-cli env list/cp/exec`。与 T2 共用 file 传输及发布校验，不复写 Temp 管理器；目标 `exec` 承担本机工作目录、退出与取消 | 两个获准环境间 cp 不覆盖不删源，掉线查目标回执；exec 返回真实输出/退出码，阻止跨空间操作和句柄转派，断开控制面有界收回，命令不重放 |
| T4 | H1 投影、P2、N1、T2 | `kk-cli space inspect`、`session history/export` 与跨 Driver 交接；H2、N2 在此共验 Builtin→Local、Local→Builtin、换 Actor、子委派 | 只读共享 Entry 和合法附件；原生会话归属精确，公开历史只交付一次，私有上下文不泄露；父 Stop/撤权对子任务生效，Join 只回传一次 |
| P3 | W1、P2、H1、H2 | 产品侧定时、通知与目录/执行树投影：持久 Work、actor/授权、幂等 occurrence；每流基线＋有界增量 | 新建/续写/分支、忙时跳过、时区补跑；撤权暂停不删记录，再加入不自动启用；LISTEN/游标缺口恢复，不按 token 或正常写入重读整树 |
| K1 | P1、H1 快照接口 | Plugin SPI/host、按用户配置/凭据/刷新租约与可回收实例、无环境无工具内部提示任务；不依赖 Harness 类型的 `PluginTool` | 同名插件两人凭据不混，换代只影响新调用；H3 内部任务沿原 taskId 恢复/停止，不触宿主、不伪造 Actor |
| K2 | K1、P2、S1 | Canvas runtime 的 Run Actor、授权/撤权、资源 pin/命令/revision 与四个插件迁移。在 SPI 定稿后分四个插件目录＋一条 Canvas 线并行 | ComfyUI/H3、Media、OpenCLI 的 Canvas 操作和 Mavis 的 PluginTool 各有独立功能证据；丢结果保留 UNKNOWN，不重复计费。Canvas 图谱、编辑、附件和历史结果仍可用 |
| K3 | N1、K1 接口、P1、T2 | Daemon 的宿主 MCP stdio/HTTP 与 `kk-cli mcp`；`kk-cli plugin` 路由至 Actor 的 Studio 插件。共享 CLI 参数/错误/媒体返回规范，连接与凭据不跨边界 | 两种 Driver 可经宿主命令实际调用；MCP 密钥不回显，换配置不混在途请求；Plugin 文件参数有界持有，失败回收、结果未知不重复调用 |
| I1 | B1、C0 目标包、T1、P2 | IDE 网关/受管视图/快照、Linux/macOS/Windows 托管与终端；真实 HTTP/WS/Range、路由迁移、服务器绑定 epoch | 两 tab 不共享活动身份；刷新可恢复、普通切 tab 原 iframe Document 不变，失权才卸载；编辑/保存/终端、扩展在支持的源工作，HTTP 限制清楚 |
| F1 | P1/P2 契约、P3 事件 | 前端空间/成员/目录与状态、定时、共享选择与权限态、导航与实时合并。早期可用记录的契约样例开发，最终切真 API | 两账号可协作；退群/停用及时失权；冷开每范围一次基线、空闲一分钟及正常操作无额外整树 GET；断线补差或只取一次快照 |
| F2 | H1/H2、N2、T2、T4 | 对话 Composer、`/agent` 草稿、双 Driver、忙时输入、待办、停止、可见历史与附件；页内上传进度、丢 ACK、离线和过期态 | 新会话/续写/Branch/Fork 均可操作，旧草稿不误发；默认上传不经对象存储，显式保存才可离线下载；Local 不宣称能覆盖原生 `read` |
| F3 | P1、K1、K2、I1 的契约 | 前端个人设置与导入导出、管理员设置、Canvas 界面、IDE 窗格。四块按现有 feature 独立写；环境选择、危险操作与密钥不在渲染层鉴权 | 可建立个人资产、管理借用、触发实际 Canvas Function、打开受管 IDE；新用户无全局目录权限；非安全 HTTP 的发消息及上传不依赖安全源 API |
| X1 | P1/P2、K1、D1 | Config Sync 新格式：导出/预检/导入本人资产，在导入者命名空间内解析 UUID；拒绝旧格式，不回灌共享/密钥/Daemon 身份 | 两个用户同名不同资源，导入冲突不静默覆盖；校验出站策略；系统配置与个人资产分离。F3 接真实控制器 |
| X2 | N1、C0 候选包、K3 工具清单 | 发行候选：唯一 Go 可执行文件、bridge 与锁定依赖/许可、code-server/Node、IDE 扩展、安装/更新/卸载与版本。阶段 4 前只用分支候选制品或外部隔离暂存 | 各平台干净安装无需开发环境，按卡片启动、升级、保留声明数据、卸载可控；候选修改不覆盖已发资产，不用宿主开发 Node 充数 |
| Z1 | 上述所有生产交付 | 集成者运行验收矩阵，架构审查者做旧入口/权限/资源生命周期负面检查，发布者按 G4 顺序操作 | 见下列“五道验收”与“发布顺序”；不以分支数、测试总数或代码已合并代替完成 |

G2a 的浏览器首发需要 F1/F2 可独立交付的基本表单、文本通路和真实服务端；不等待所有面板。G2b 需要 T2/T4 的最小可用版本，不能依赖以后才交付的附件或历史功能。C0 不阻塞非 IDE 的开发证据；B1 可用已有归档验证协议机制，I1、X2 和发布必须用最终候选重验。对同一依赖项，表中的“接口”只放行独立开发，不放行其生产集成或用户验收。

## 五道验收

1. **模型、权限与存储**：空库 PostgreSQL 17 执行 V1 和全部相关 seed；探针覆盖合法共享、错误复合键、去重只复用字节不分发权限、撤权与两人发送/审批/归档/触发同刻竞争、旧事务不能复活资格。A-01/B-01/C-01 在 G1 有原型凭证；A-05 在 G2a 以真实预约、消费、下载授权及引用计数独立验收。
2. **一次真实工作**：成员建空间、选择自己的或获准共享的 Agent 与可用环境；两位用户各完成一次发送、切换、Fork、Run 和失权。四种 Builtin Provider 协议与模型组按已有契约回归，五个 Local runtime 用明确授权的真实 CLI 验证支持的行为；模型替身仅证明平台状态机。在线保存一个正式原件，离线后仍能下载；仅附 Temp 的历史不伪装成正式附件。
3. **故障和跨网**：慢消费者/满窗口时控制仍可用；断网、重复接纳、进程退出、receipt 丢失、节点换主、续租失败分别得到唯一/未确认结果。真实 NAS 非回环 HTTP 与可信 HTTPS/localhost 分别验；两个环境做文件与命令，强制中转及恢复。正式记录用生产流与真实 `kk-cli`；沙箱模拟网页、普通 HTTP 上传、只测到有 WebRTC 构造器均不算通过。
4. **完整工作台与退役**：跨前端可见页、Java HTTP/WS、Daemon 能力、SQL 写入方、配置导入/导出、POM/锁文件、安装器、E2E 目录与文档验证。退役清单见下；产品测试的旧断言用同等或更强的新行为断言替换，不能只删测试。四个插件仍可被真实产品路径调用；涉及外部计费的远端服务单列真实验收，不能拿 fake 的业务结果冒充。
5. **可交付证据**：每条线提交可复核 SHA、测试命令、预期/实际结果和未通过项。每次集成复核真实 diff；关键路径按仓库 JaCoCo 目标和实际覆盖门禁，Java 用 JDK 21、Spotless 只触改动文件。最终保存两个仓库 SHA、CI run、端到端报告、制品清单、摘要和清理记录。任何 required 项跳过、失权、不可计量费用或 CI 未通过，只能报告未完成。

定向验证沿用[开发与测试入口](operations/development-and-testing.md#e2e)。开发期按行为选 PostgreSQL IT、Go 测试、Vitest、Chromium；Java 例如 `env JAVA_HOME="$JAVA_HOME_21" mvn -pl work -am -Dtest=DurableWorkStoreIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false test`，只有目标测试实际执行才有效。集成期按[矩阵](../scripts/dev/verify/e2e/run.sh)分别跑免费 L1、双节点 `--distributed`、`--ui`、宿主 tools、Canvas、准许的真实 Provider/branch；分布式组合互斥时分开，不用 `--only` 代替前置开关。新场景先登记 case 和 `requires`，再更新运行文档。对全文档、[生成物](../scripts/dev/verify/generated-contracts/README.md)、[敏感数据](../scripts/dev/verify/repository/check-sensitive-data.mjs)和[版本](../scripts/dev/verify/repository/check-version-alignment.mjs)分别检查；不把 `dev` 镜像构建视作全量 CI。

**旧路径删除判据**：淘汰 Workspace 管理路由/分配与默认值、旧放置表/seed、`SET_ENVIRONMENT`、`bash` 模型工具名、平台 Skill 与平台 MCP 的代码、控制协议和数据库结构、`harnessContributors()` 与插件的 Harness 编译依赖、旧 H2 隧道/`EnvironmentTunnel`、`/ws/events`、旧 Daemon 可执行入口和安装/示例命令。同步清除真实调用方、生成 Schema、协议 golden、权限规则和文档导航；保留仍有独立用途的 `process.exec`、语言服务器、用户的原生 shell/Skill、通用对象存储、Canvas 和四插件。不留双入口、开关回退旧实现、永不调用的适配器或旧版 V2 迁移；安装器遇不受支持的旧基线明确报错，不自动清空东西。

## 发布顺序与失败处理

1. **准备，不发布。** 开工前记录主仓 `dev/main`、code-server `kk-studio` 及远端实际 SHA；只带入经审核的设计/相关工作树改动，不覆盖既有未提交修改。以独立 worktree 分支集成，Git 保护规则照常生效；无授权不提交到远端。Studio 与 Daemon 使用相同的主仓发行版本；code-server 版本及归档由 [runtime-manifest](../daemon/runtime-manifest.json) 固定。实际使用前重新核对两仓 tag 和 Release 均未占用。不得移动 tag 或覆盖资产。
2. **候选联调，不让发布反过来成为原型依赖。** code-server 的 [Managed release 工作流](https://github.com/fengwk/code-server/blob/b9c1ca6a32f1e352bcc0dd3175298872aa0622f6/.github/workflows/managed-release.yml)用 `kk-studio` 分支构建候选归档，核五个 source metadata、包内 Node、受管视图回归。主仓候选使用这组锁定 SHA 的测试归档做全功能联调；不提前改生产 manifest 指向不存在的 URL。按授权推送候选分支，用 [docker-publish](../.github/workflows/docker-publish.yml) 的 `workflow_dispatch(validate_only=true)` 跑完整门禁，不发布镜像。另跑未纳入该 workflow 的真实模型/UI 等验收。
3. **先发 code-server。** G3 通过、确认最终 fork SHA 后，才推匹配的新 `v…-kk.…` tag。核验 GitHub Release 五平台归档、`.sha256`、source metadata 及包内 Node；验证真实使用的归档和 checksum，不只看网页是否出现 tag。失败留在此步；已用的版本不可覆盖。
4. **再锁 Daemon 依赖。** 把上步已核验的版本、五个 URL/SHA256 写入 [runtime-manifest](../daemon/runtime-manifest.json)。主仓五个版本值对齐（根 POM 的 version 与属性、Daemon、IDE 扩展及前端）。在包含最新 `origin/main` 的候选提交上运行全量 `validate_only`，其中包含五平台 Daemon 归档的暂存与原生烟测，不发布；用最终归档重验安装、IDE 与真实 bridge 冒烟。源或摘要不同于 G3 候选时重验受影响链路。
5. **主仓合入与发布。** 按批准的 PR/分支治理将已验候选合入 `dev/main`，核对实际 main SHA 的全量 Java、前端、Daemon 矩阵与 `main` 镜像 digest；只要 main 变更就重新验证相应候选。然后在已合入 main 的准确提交打匹配的 `v<version>` tag。核验 Daemon Release 的 linux-amd64、linux-arm64、macos-amd64、macos-arm64、windows-amd64 归档、元数据与 SHA256；核实发布的命令名确为 `kk-cli`。项目 tag、镜像、code-server 发行、Daemon 发行缺一不能写“发布完成”。
6. **恢复与停点。** 空库部署演练使用隔离 PostgreSQL/MinIO、独立测试账号与卷。失败按具体提交/测试/平台修复，不降低门禁或切回旧协议遮掩；未发布可在隔离集成线修正，不改 Git 历史。正式发布后勘误用新版本，不覆盖原资产。真实旧库迁移、删除数据、更换 NAS 现有服务或线上回滚不属于本授权；运行方需要另定备份、恢复与切换。清理只针对本任务自己的 worktree、临时容器、网络/卷、测试凭据和进程。

## 离岗前的一次授权

批准计划与授权写远端、使用额度是不同决定，可在一条回复中同时完成。建议批准：两个指定仓库的隔离开发、定向检查、候选分支/PR、CI、通过门槛后常规合并，以及上述两个**新** tag 与 Release；仅用 NAS 临时隔离容器验证，无公网监听、宿主绑定卷、特权或现有部署变更。只接受已有且可按政策使用的认证途径，不在聊天中收集明文密钥，不把任何注册 token、模型凭据或宿主 HOME 挂入测试容器。

真实供应商、CLI 订阅额度和收费插件另给**允许的测试账号/环境、成本或调用数上限**；没有明确许可则默认零付费，不自行登录、购买、充值或使用他人的订阅。五个 CLI 的安装不是五个账号已可用的证明。缺权限、外部服务/登录不可用、真实模型达预算或必要原型推翻产品前提时，留存证据并继续所有独立工作；只在没有安全且获准的下一步时停在相应门槛，集中列出最小外部动作。无需人为逐切片确认；不承诺会话或运行环境失效后还能无人值守运行，持久记录用于继续而非伪造完成。
