# Daemon

要修改宿主机上的行为，先判断请求从哪里进入。同一个 Go 可执行文件 `kk-cli` 既能常驻运行 Environment Daemon，也提供本机维护和执行期命令。只想接入主机时，直接按[安装与运行](../docs/operations/environment-daemon.md)操作，无需编译源码。

```mermaid
---
title: 命令入口
---
flowchart TD
  H["服务账号终端"] --> M["本机检查"]
  M --> C["卡片目录"]
  S["系统服务"] --> D["常驻 Daemon"]
  D --> C
  E["执行中的 Agent"] --> I["本机执行句柄"]
  I --> D
  D --> L["工具、语言服务器、IDE"]
```

`daemon check` 不需要执行句柄。异常视图备份由用户在 Web 的[环境列表恢复](../docs/operations/environment-daemon.md#本地-ide-草稿恢复)。`kk-cli lsp list` 则要从内置 Agent 的 Bash 或 Local Agent 执行中通过本机进程间通信（IPC）调用，不能在普通管理终端模拟，也不是直接请求 Studio。远程 `environment exec` 接收参数向量，不把整行当 Shell 命令解释。

## Development

### 从改动找到回归入口

| 改动 | 从哪里跟进 | 在 `environment/` 下验证 |
| --- | --- | --- |
| 绑定、检查和启动 | [命令定义](cmd/kk-cli/cli_arguments.go) → [命令分派](cmd/kk-cli/main.go) → [启动过程](cmd/kk-cli/daemon.go) → [卡片与锁](internal/card/store.go) | `go test ./internal/card ./cmd/kk-cli`，关注[独占运行和中断恢复](internal/card/store_test.go) |
| 执行期命令与帮助 | 以 `kk-cli thread history list --help` 为例，从[公开路径与操作名](internal/executionipc/studio_operations.go)查 `thread.history`，再对照[服务端权限表](../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ExecutionCallOperations.java) | `go test ./cmd/kk-cli -run Help`，区分离线语法和执行期授权 |
| 语言服务器（LSP） | [查询](cmd/kk-cli/lsp_query.go)和[受管包状态](internal/lsp/packages.go) | `go test ./internal/lsp ./cmd/kk-cli`，核对[平台矩阵](internal/lsp/releases_test.go) |
| Local Agent 会话 | [Go 宿主](internal/localagent/turn.go)与 [Bridge 联调](localagent-bridge/README.md) | `go test ./internal/localagent`，桥接端另按联调说明运行 Node 测试 |
| Git 快照 | [引用与索引发布](internal/workspace/snapshot.go) | `go test ./internal/workspace`，关注[索引发布中断](internal/workspace/publication_test.go) |

### 协议生成与构建

使用 Go 1.27.4，把[指定版本的 `protoc` 和 `protoc-gen-go`](../docs/environment/spec.md#开发与跨语言验证) 放入 `PATH`。协议以 [平台协议目录](../server/platform/daemon-server/src/main/protocol/) 的 `.proto` 为准。修改协议后从仓库根目录运行：

```sh
environment/scripts/generate-protocol.sh
environment/scripts/check-generated.sh
```

CI 逐字节比较 Go 生成文件，包括版本头。能力 Schema 从 Java 类路径资源复制，Java 一致性测试要求副本逐字节相同。[协议测试](internal/protocol/golden_test.go) 覆盖 [32 个二进制样例](../server/platform/daemon-server/src/main/protocol/golden/)：25 个控制信封、5 个 Local Turn 样例和 2 个注册样例。

从仓库根目录复现 [Daemon CI](../.github/workflows/daemon-ci.yml) 的 Go 检查：

```sh
cd environment
test -z "$(gofmt -l $(find . -name '*.go'))"
go vet ./...
go run honnef.co/go/tools/cmd/staticcheck@v0.8.2 ./...
CGO_ENABLED=0 go test ./...
```

Linux 和 macOS 还运行 `go test -race ./...`。交叉编译覆盖 Linux、macOS、Windows 的 amd64 和 arm64；[正式发行](../.github/workflows/daemon-release.yml)只提供带受管 code-server 的五个平台，不含 Windows arm64。Java 集成测试和端到端测试夹具直接编译 `kk-cli`，不等于验证完整发行包。

### 从发行包到常驻服务

1. [打包脚本](../scripts/daemon/prepare-release.sh) 将 `kk-cli`、受管 code-server、Local Agent Bridge、`ide-extension/` 下的 JavaScript 扩展与许可声明放入归档。
2. 安装器在发布前运行暂存的 `kk-cli daemon bind --studio <origin> --env <deploymentUUID>.<environmentId>`。绑定码从非终端标准输入读取一行，交互终端则无回显输入。运行中的卡片拒绝重新绑定，重装先停服；兑换成功后，旧注册凭据立即失效。
3. Windows 计划任务直接执行 `kk-cli daemon start CARD`，Linux 和 macOS 通过每张卡片的受管启动脚本执行。进程持有该卡片的独占运行锁，状态与配置按卡片隔离。

`CARD` 优先使用小写规范部署 UUID、点号和正十进制环境 ID 组成的完整选择器。精确名称或单独的数字 ID 必须唯一匹配。`--card-root <绝对目录>` 可切换卡片存储根；`start` 的选择器后还可加 `--runtime-dir <绝对目录>` 指定运行时发行目录。参数和错误见[命令参考](../docs/environment/kk-cli.md)。

### Managed language servers

在有 `READ` 的活跃执行内用 `kk-cli lsp list` 查看本卡片和平台可用的服务器。安装和卸载都要求 `MANAGE_RESOURCE`。环境使用者可用 `kk-cli lsp install SERVER` 安装受支持的发行包，只有所有者能用 `kk-cli lsp uninstall SERVER` 卸载。Studio 不下发语言服务器配置；Daemon 按固定摘要校验归档并按卡片管理。查询读取磁盘文件，不读取工作台未保存的草稿。

[Linux amd64 互操作检查](../scripts/dev/verify/linux-lsp-interop.sh) 在临时 HOME 中测试真实 TypeScript、Pyright、gopls 和 clangd 包，需要 Node 24 或更高版本及 Go。将 `KK_LSP_TEST_ARCHIVES` 设为已下载归档所在的绝对目录可复用下载，摘要校验仍生效。

### Managed Explorer refresh

内置 `write`、`edit` 成功后通知 LSP，并为工作区包含解析后文件路径的每个已连接视图合并排队刷新。Bash 等外部写入不发通知。

IDE 桥接只发送固定的 `refreshExplorer` 操作。扩展在支持的受管工作台调用 `kk-studio.refreshExplorer`，不会主动展示文件树、保存或重载文档。缺少该命令时仍可手动刷新。

## Package boundaries

先看[环境架构](../docs/environment/README.md)了解与 Studio 的分工。下表除入口外均位于 `internal/`。

| 包 | 职责与边界 |
| --- | --- |
| `cmd/kk-cli` | 分派本机维护、执行 IPC 和内部辅助命令，组装常驻进程 |
| `card` | 卡片目录、绑定码兑换、`install.lock` 与 `daemon.lock` 双锁 |
| `config` | 启动配置检查、环境快照校验和发行版本 |
| `update` | 在线更新事务与回滚交接 |
| `transport` | Noise IK 控制通道、中继与 WebRTC、IDE 数据路由、S3 预签名传输 |
| `capability` | 在 runtime、mux 和 protocol 之上注册能力、协商版本和分派流 |
| `runtime` | 会话、配置就绪与热更新、心跳、能力调用、取消与重放、结果编码和宿主信息 |
| `coding` | 文件、检索、图片解码与命令执行，含 image、keylock、search；内置 Shell 用配置或进程 PATH 中的 Bash 执行 `bash -lc` |
| `ide` | 受管工作台生命周期与网关；documents 协调客户端，documentstore 保存共享草稿 |
| `workspace` | 受管 Git 工作区创建、快照、检查、重建与托管目录删除 |
| `temp` | 工作区临时目录、2 GiB 配额回收、租约与删除标记 |
| `localagent` | 桥接进程监管、逐回合记录持久化和重连核对 |
| `hostmcp` | 组合 lsp、native、toolcli，运行宿主 stdio/HTTP MCP |
| `lsp` | 受管发行包、服务器发现、进程会话池、本地查询与文件支持报告 |
| `skillset` | 限定范围发现项目技能，限量解析 SKILL.md 并校验元数据 |
| `skillstore` | 安装内置 kk-cli 技能，校验、替换并列出当前卡片的技能包，清理中断的暂存目录 |
| `protocol` | Go protobuf 生成消息，不直接编辑 |
| `id` | 规范正十进制业务 ID |

以下基础包不依赖其他内部包：

| 包 | 职责 |
| --- | --- |
| `mux` | 双向流多路复用与 Noise IK 加密 |
| `native` | 跨平台进程树监管和操作系统私有资源 |
| `executionipc` | `127.0.0.1` HTTP 与流式通信、短期持有者句柄 |
| `toolcli` | 环境服务器和个人插件的 MCP 参数解析与输出格式化 |
| `textcodec` | UTF-8、UTF-16 与传统字符集的检测和解码 |
| `uuid` | 规范 UUID 生成与校验 |
