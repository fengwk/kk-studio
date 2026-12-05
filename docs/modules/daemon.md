# Environment Daemon

Environment Daemon 是部署在目标宿主上的 Go 独立进程，负责把 Platform 的能力调用安全地执行在该主机的文件系统、进程与工具链中，并托管 code-server IDE。控制连接只承载协议与数据；连接中断后，进程内已接受的任务仍由同一 Daemon 管理。每个 Environment 使用自己的配置、注册凭据、运行数据与 Daemon 实例。安装与运行入口见 [Environment Daemon 安装与运行](../operations/environment-daemon.md)；模型工具契约见 [内置工具](builtin-tools.md)。

Daemon 源码位于 [`daemon/`](../../daemon/)，由 Go 1.27.4 构建为独立可执行文件；扩展宿主桥接使用 JavaScript，随 IDE 扩展目录一起分发。发行归档中的 Node 和 ripgrep 属于受管 code-server，分别用于运行 IDE 和支持工作区搜索、快速打开。目标主机无需安装 Go、JDK、Node 或 ripgrep；Bash 与配置中的语言服务器由宿主提供。

## 启动与本地状态

入口为 [`cmd/kk-studio-daemon`](../../daemon/cmd/kk-studio-daemon/main.go)。Daemon 支持 `--help`、`--version`、只读 `--check-config <绝对路径>`、长驻服务 `--config <绝对路径>`，可选 LSP 的 `--lsp-profiles` / `--install-lsp` / `--lsp-config`，以及本地恢复 `ide-recovery list|export|archive`（导出与离线归档仅支持 Linux/macOS，见[本地 IDE 草稿恢复](../operations/environment-daemon.md#本地-ide-草稿恢复)）；未知或多余参数失败关闭。配置缓存包含 `{environmentId, version, daemonConfig}`，同目录 `daemon.token` 存放注册凭据。配置字段为 `studioUrl`、`bashExecutable`、`lsp` 与 `proxyUrl`；token 不写入配置 JSON，也不接受 token 命令行参数。配置读取会拒绝未知字段、重复 JSON 键和不符合约束的值。

`daemon.json` 的父目录是运行数据目录。发行资源与 Daemon 可执行文件位于同一个发行目录，code-server 位于其中的 `runtime/code-server/`，IDE 扩展位于 `ide-extension/`。Daemon 在启动时取得数据目录锁，避免同一 Environment 被多个进程同时运行；安装锁由独立安装 helper 管理。目录锁覆盖整个 Daemon 生命周期：退出时先收敛受管原生进程，最后释放目录锁。POSIX 下私有目录与敏感文件分别采用属主权限。运行数据包含配置和 token、锁、IDE 数据、Temp 清单与最近一次更新诊断；实际布局由发行版定义，参见 [安装与运行](../operations/environment-daemon.md)。

## kk-cli 卡片与执行期入口

[`kk-cli`](../../daemon/cmd/kk-cli/) 是独立的 Go 入口。`kk-cli daemon bind --studio <origin> --env <uuid>`
只通过验证 Studio 身份的 HTTPS 或受信回环 HTTP 兑换一次性绑定码；不跟随重定向。终端输入不回显，无终端时从
标准输入读一行。绑定码只进入 POST 请求体。兑换成功后，在 `~/.kk-studio/environments/<environmentId>/`
一次发布整张卡片：`daemon.json` 保存 `studioOrigin`、`environmentId`、`environmentName` 和 `studioPublicKey`
（base64 编码的 32 字节 X25519 公钥），`daemon.token` 单独保存凭据。POSIX 上目录为 `0700`、两份文件为
`0600`；Windows 使用受保护的当前用户专用 ACL。已绑定的目录不会被覆盖。

`kk-cli daemon start <name|uuid>` 按 UUID 或精确名称查找卡片，重名时使用 UUID。该入口验证本地卡片并取得
`daemon.lock`；常驻运行在此入口尚不可用。`kk-cli --help` 和各命令组的 `--help` 列出当前语法。

执行期命令包括 `space inspect`、`session history|export`、`env list|cp|exec`、`mcp list|call` 和
`plugin list|call`。它们从 `KK_IPC_ADDR` 读取回环地址，从 `KK_EXECUTION_HANDLE` 读取执行句柄。客户端向
`POST /v1/call` 发送 JSON `{operation, args}`，以 `Authorization: Bearer` 携带句柄。服务端在验证句柄及其允许
的操作后，将执行身份与请求交给处理器；处理器收不到 bearer。未接入的操作返回暂不可用，有结果时 CLI 输出 JSON。

[`executionipc`](../../daemon/internal/executionipc/) 在内存中为每次执行签发随机 256 位句柄；句柄绑定执行和回合，
不随 Daemon 重启恢复。逻辑终态、撤权或放弃等待时，运行时撤销句柄，后续请求被拒绝，在途处理器的上下文被取消。
启动子进程时，执行环境覆盖量同时将 `kk-cli` 所在目录放在 `PATH` 最前。IPC 只提供回环上的执行授权，不隔离同一
操作系统账号下的进程。

## 控制会话与运行时

主要实现位于 [`internal/runtime`](../../daemon/internal/runtime/) 和 [`internal/transport`](../../daemon/internal/transport/)；控制协议的唯一 Schema 是 [`control.proto`](../../platform/daemon-server/src/main/protocol/control.proto)，Go 生成代码在 [`internal/protocol`](../../daemon/internal/protocol/)。服务端先绑定 Environment 并发送 SETTINGS，再发送完整 ENVIRONMENT_CONFIG 快照；配置可用后 Daemon 进入 READY。配置校验失败时 Daemon 上报状态并等待修复，不会把无效配置作为已应用配置公布。

控制流的单次接收超时只结束本次等待；正在读取的帧由下一次接收继续取得，不重置控制流或并行的 IDE 流。Daemon 定期发送心跳；连接中断后按退避策略重连。能力调用通过 invocation journal 去重，并在重连后响应 RECOVER，使已受理任务可以恢复对账而不重复执行副作用。取消、超时和关停都由运行时协调执行器收敛；子进程只有在受管范围结束得到确认后才报告退出。运行状态通过 READY、HEARTBEAT 和 RUNTIME_STATUS 上报。

### 点对点中转

READY 后，Daemon 接受 Studio 打开的 `relay`，先验证本次注册的实例、路由代次和公钥，再在流内响应端到端 Noise IK。首个加密 `AUTH` 必须提交 32 字节秘密，并与 Studio 给出的引用及握手对端公钥匹配；过期或已消费的许可会被拒绝。内层 `file` 流以优先级 2 打开，空参数回显探针不访问宿主文件系统；未获准的流不受理。`ControlConnection.OpenRelay` 使用已签发的票据发起同样的内层连接。

### 能力装配与运行时调度

`internal/runtime` 负责会话、能力调用、取消与终态对账；Transport 提供连接和资源端口，coding、LSP 与 IDE 实现各自的能力。配置更新只有在候选配置验证及资源准备成功后才发布为有效快照，旧资源代际继续服务已经接受的调用，直至调用结束。

Studio 是卡片配置的权威，本地 JSON 是最后接受配置的缓存。候选快照按版本串行校验和应用；有效候选会更新缓存与运行快照，失败时保留已生效配置并报告对应错误。代理或 LSP 配置变化不会改变已受理调用正在使用的资源代际。

## 能力与宿主资源

Go 能力实现位于 [`internal/coding`](../../daemon/internal/coding/) 与 [`internal/lsp`](../../daemon/internal/lsp/)。文件读写与编辑、查找与检索、命令执行及 LSP 查询均在 Daemon 侧执行。检索由 Go 实现，不依赖外部 ripgrep。文件写入与编辑在提交前先计算完整 review；review 超出传输预算时整次调用在写入前被拒绝，不会留下已改文件却无法送达审批内容的状态。命令执行在进入原生监管器或输出存储之前失败时报告未执行事实，已进入执行后的失败才声明副作用可能发生。能力 Schema 的源是 harness 的 Java classpath 资源，`internal/capability/schemas` 是生成副本；同步脚本比较去掉尾部空白后的文本，Java 一致性测试再按字节校验。完整模型可见说明见 [内置工具](builtin-tools.md)。

### Agent 上下文

`agent.context` 按调用传入的绝对 `cwd` 读取宿主上下文，不执行技能或安装器。技能来自
`~/.agents/skills/*/SKILL.md` 和 `<cwd>/.agents/skills/*/SKILL.md`，使用单一 YAML front matter 文档中的
`name` 与 `description`；同名时项目技能优先。每个技能根最多扫描 512 项、读取 128 个技能，每个技能文件最多
64 KiB。技能根内只允许不越界的相对符号链接。Daemon 每次调用重新检查文件和目录，只按文件内容缓存解析后的技能元数据；
修改、替换或删除源文件在下次调用生效。

规则按全局、项目顺序返回，连同各自的绝对来源路径：全局默认 `~/.agents/AGENTS.md`，可由调用传入的
`builtinAgentsMdPath` 覆盖；项目为 `<cwd>/AGENTS.md`。每个规则文件最多 32 KiB。不存在的默认文件无需创建；
显式配置的文件必须存在。读取失败、无效文件或超限返回错误，不返回部分上下文。请求和结果字段见
[原子能力目录](harness-environment.md#原子能力目录)。

### 命令执行环境

命令使用配置的 Bash 以非交互登录 shell 执行；Daemon 只用自身 PATH 解析该 Bash，并在启动与每次应用配置时
运行登录 shell 采样一次登录环境。LSP 可执行文件发现、`read` header 的 `lsp:` 支持判定与语言服务器启动都用
这份登录环境，查找不回退到 Daemon 环境；语言服务器子进程的环境是 Daemon 进程环境叠加采样变量。启动时采样
失败只记录本地日志并照常启动，LSP 在下次成功应用配置前不可用；应用配置时采样失败上报为该次配置应用失败。
修改登录配置后，下一次命令会重新加载它；重新保存卡片或重启 Daemon 可刷新 LSP 使用的快照。

### 原生进程监管

子进程由 [`internal/native`](../../daemon/internal/native/) 的平台监管器管理。POSIX 使用独立 session 与受控 helper 收敛进程范围；Windows 使用 Job Object。工作目录不是文件系统沙箱：进程以 Daemon 运行用户的操作系统权限访问文件。宿主必须提供 Bash 及需要的语言服务器。

命令与检索的较大输出写入宿主 [Temp](../../daemon/internal/temp/)，结果保留有界预览和 `details.textOutput.path`，可用 `read` 分页或 `grep` 检索。文件位于 `<cwd>/.kk-studio/temp/<environmentId>/<entryId>/`，命令使用其工作目录，检索使用搜索目录（单个文件则使用其所在目录）。首次创建 `.kk-studio/temp` 时独占创建内容为 `*` 的 `.gitignore`，不改已有文件；工作目录不可写时无法保存完整输出，结果仍提供预览。

Temp 在 Environment 数据目录保存清单，使 Daemon 重启后能查询发布回执与继续清理。每张 Environment 跨工作目录合计 2 GiB，包含在途预留和 `.part` 中的字节。写入先预留，再校验实际大小和 SHA-256，以不覆盖的方式原子发布；回执记录条目 ID、相对路径、大小、摘要与发布和到期时刻。条目发布 72 小时后不再接受新读取租约。Daemon 启动时及每 30 分钟独立清理，不扫描工作目录；配额不足时，先清理过期条目，再按发布时间从早到晚回收。活跃写入、读取租约和执行持有不会被回收；没有可回收空间则拒绝写入。

二进制资源通过 [`internal/transport`](../../daemon/internal/transport/) 申请服务端票据并直接传输，不经控制消息承载字节。更新由 [`internal/update`](../../daemon/internal/update/) 负责。受管在线更新会临时暂停监管：先停止受管原生进程并拒绝新启动。若停止受管进程失败、安装器未能准备就绪，或安装器报告失败且 Daemon 仍在运行，则恢复监管；成功交接后保持暂停。监管器关闭（`Close`）后不可恢复。

### LocalAgent

[`LocalRuntimeHost`](../../daemon/internal/localagent/) 为每个回合启动一个单独监管的 Node 24 [bridge](../../daemon/localagent-bridge/README.md)。bridge 通过 OAR 按原生会话 ID 恢复历史。逻辑终态使回合句柄失效；只有原生监管层能独立确认进程范围退出。

macOS 的原生 helper 每 200 ms 通过 sysctl 对受管根采样，以 PID 与启动时间登记已观察的后代，包括改变 session 或进程组的进程。回收需确认原 session（含其进程组）和所有已登记后代均已退出。如果脱离原 session 的后代在首次被采样前已脱离受管进程树（例如在两次采样之间完成双重 fork），helper 可能无法观察到它，退出回执不覆盖这类进程。Linux 使用 subreaper 收养，Windows 使用 Job Object。

## 受管 IDE

IDE 由 Daemon 管理 code-server 进程与视图生命周期，相关代码位于 [`internal/ide`](../../daemon/internal/ide/)。IDE HTTP 请求和 WebSocket 数据经 transport 与控制连接复用转发。本地视图取消时，transport 立即让 IDE 流的写入超时，以解除流控阻塞，无需等待对端回帧；请求退出前等待已启动的期限回调结束，再释放视图租约。JavaScript 扩展位于 [`ide-extension/`](../../daemon/ide-extension/)，通过 loopback 桥接与 Daemon 通信，使用 VS Code 公共 API 管理终端、工作区、脏文档、恢复内容与窄屏布局。code-server 的 Node 运行时属于 IDE 发行文件，不承载 Daemon 逻辑。视图绑定、租约和浏览器入口见 [IDE 模块](ide.md)。

## 开发与验证

需要 Go 1.27.4、`protoc` 和 `protoc-gen-go`。从仓库根目录生成并校验协议：

```sh
daemon/scripts/generate-protocol.sh
daemon/scripts/check-generated.sh
```

Go 工程定向检查示例：

```sh
cd daemon
gofmt -w <changed-files.go>
go vet ./...
CGO_ENABLED=0 go test ./...
```

`MuxIdeCrossLanguageTest` 用真实 Java ↔ Go Noise Mux 和本地 HTTP 上游检查控制帧定界、视图 epoch 拒绝、Range/206、WebSocket 升级结果与半关闭。该测试使用测试身份，不覆盖生产 WebSocket 准入、Daemon 注册或浏览器网关。验证时从仓库根目录运行：

```sh
(
  set -e
  export JAVA_HOME=/usr/local/opt/jdk21
  peer_dir=$(mktemp -d)
  trap 'rm -f "$peer_dir/peer"; rmdir "$peer_dir"' EXIT
  (cd daemon && CGO_ENABLED=0 go test -c ./internal/transport -o "$peer_dir/peer")
  IDE_MUX_TEST_PEER="$peer_dir/peer" mvn -q -pl platform/daemon-server -am \
    -Dtest=GoldenTest,SessionTest,SessionRevisionTest,SessionWireTest,ControlProtocolCodecTest,MuxIdeCrossLanguageTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
)
```

扩展宿主测试使用 Node 内置测试运行器：`node --test daemon/ide-extension/extension.test.cjs`。真实生产链路和浏览器验收入口见 [开发与测试](../operations/development-and-testing.md)。

上级：[系统设计](../system-design.md)。相关文档：[Harness Environment](harness-environment.md)、[内置工具](builtin-tools.md)、[IDE](ide.md)、[Environment Daemon 安装与运行](../operations/environment-daemon.md)。
