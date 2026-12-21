# Daemon 规格契约

本篇定义 Environment Daemon 的发行基线、卡片目录权限、Execution IPC 与能力引擎硬限额、配额回收参数、LocalAgent 账本预算，以及本地开发与跨语言互通验证命令。

## 发行基线与卡片布局

- **工具链与运行时**：源码位于 [`environment/`](../../environment/)（Go `1.27.4`）；目标主机无需安装 Go、JDK 或 Node，发行包复用受管 code-server `4.150.0-kk.2` 内嵌的 Node `24.22.3`（详见 [`environment/runtime-manifest.json`](../../environment/runtime-manifest.json)）。
- **协议唯一源**：Protobuf 协议源位于 [`server/platform/daemon-server/src/main/protocol`](../../server/platform/daemon-server/src/main/protocol)，Go 生成代码位于 [`environment/internal/protocol`](../../environment/internal/protocol/)。
- **卡片目录与权限**：默认根 `~/.kk-studio/environments/<uuid>/`（可用 `--card-root` 覆盖），POSIX 目录权限 `0700`、`daemon.json` 与 `daemon.token` 权限 `0600`（Windows 使用当前用户专用 ACL）。`daemon.json` 存储 `studioOrigin`、`environmentId`、`environmentName` 与 32 字节 X25519 `studioPublicKey`。
- **双重锁与发行目录**：外层操作锁为 `~/.kk-studio/environments/install.lock`（官方安装器已持锁时传内部标志 `--install-lock-held` 复用），单卡运行锁为 `<uuid>/daemon.lock`。受管程序位于 `<uuid>/lib/kk-cli(.exe)`，同级包含 `runtime/code-server/`、`ide-extension/` 与 `runtime/localagent/`。
- **干净卸载与离线删除**：卸载脚本传 `--delete-card-data`（Windows `-DeleteCardData`）在外层锁保护下停服并删除 `<uuid>/`；离线后可在 Studio 调用 `DELETE /api/platform/environments/{id}?expectedVersion=<n>`（在线返回 **409 `ENVIRONMENT_ONLINE`**）。

## 运行时与能力引擎限额

| 子系统 | 关键限额与超时参数 |
| --- | --- |
| **Execution IPC** | 256 位随机内存 bearer；`POST /v1/call` 请求 ≤ **1 MiB**、响应 ≤ **4 MiB**、断连授权宽限 **15 秒** |
| **宿主 MCP 与 `toolcli`** | 单服务连接/列表/调用共享超时默认 **120 秒**；`@path` / `--args` ≤ **1 MiB**；文本直出 ≤ **64 KiB**；大返回值落盘至 `<cwd>/.kk-studio/temp/<environmentId>/<entryId>/` |
| **文件、审批与 Journal** | 写/编前 review ≤ **1 MiB**（超限落盘前拒绝）；工具内联输出 ≤ **50 KiB**（preview head 4 KiB / tail 8 KiB）；调用记录 journal ≤ **1024** 项（未 ACK 退出记录不驱逐，满载拒新调用） |
| **Agent 上下文（`agent.context`）** | 扫描 `<卡片根>/skills/*/SKILL.md` 与 `<cwd>/.agents/skills/*/SKILL.md`（每根 ≤ **512** 项、最多 **128** 技能、单技能 ≤ **64 KiB**、仅允许不越界相对符号链接）；`skillsOnly=true` 跳过所有规则读取。全局与项目规则文件（`~/.agents/AGENTS.md`、`<cwd>/AGENTS.md`）单文件 ≤ **32 KiB**、总 `detailsJson` ≤ **1 MiB** |
| **原生进程监管** | macOS 辅助进程每 **200 ms** 通过 `sysctl` 采样登记后代（两次采样间脱离原 session 的双重 fork 不保证可观察） |
| **受管 Temp 配额** | 清单存于 `temp-manifest-v2/`；每卡跨目录总配额 **2 GiB**（含预留与 `.part`）；发布 **72 小时**后停发新读租约；启动及每 **30 分钟**回收；墓碑保留 **7 天**；跨环境复制超时 **30 分钟** |
| **LocalAgent 账本** | 逐回合持久化 `local-turns/<turnId>.json`：最多 **128** 条记录、未 ACK 正文预算 **1 MiB**、单记录硬上限 **4 MiB**、非活跃保留 **24 小时**；单条工具输出入库裁剪 ≤ **4 KiB** 文本且不存图片 base64；`ATTACH(seal_if_unstarted)` 区分 `DEFINITIVE_REJECTION` / `SEALED` / `PRE_PROCESS_FAILURE` |

## 技能安装与发现

公开 HTTPS 仓库通过 go-git 直接连接，逐次校验目标地址和重定向，不使用主机 Git、代理或登录凭据。只读取提交树，不执行仓库代码。预览时解析分支或标签；安装和更新重新核对完整提交 ID。网络读取预算 64 MiB，检出的文件内容合计不超过 128 MiB，最多 4096 个文件、目录深度 12、单技能 16 MiB。读请求上限 30 秒，写请求 120 秒。

技能名称源自 `SKILL.md` 的 YAML 字段 `name`，去首尾空白后为 1–128 个 Unicode 码点，不含控制符和换行；`description` 为非空字符串。按名称精确匹配，最多声明 128 个不同名称。平台安装的目录名由卡片分配，不从技能名推导。卡片上的 `skills.json` 记录来源、引用、提交和内容摘要。更新或移除要核对本地摘要，不能覆盖手工修改。文件发布在 `skills.lock` 下进行；先写恢复意图再替换目录和清单。中断后下次管理或技能发现先核对事务并恢复，证据不足拒绝写入。

## 开发与跨语言验证

需本机安装 Go `1.27.4`、`protoc` 与 `protoc-gen-go`：

```sh
# 协议生成与一致性校验（仓库根目录）
environment/scripts/generate-protocol.sh
environment/scripts/check-generated.sh

# Go 静态检查与单测
(cd environment && go vet ./... && CGO_ENABLED=0 go test ./...)

# IDE 扩展宿主单测
node --test environment/ide-extension/extension.test.cjs
```

Java 与 Go 跨语言 Noise Mux 及 IDE 互通测试（需 JDK 21）：

```sh
(
  set -e
  export JAVA_HOME="${JAVA_HOME_21:-$JAVA_HOME}"
  peer_dir=$(mktemp -d)
  trap 'rm -f "$peer_dir/peer"; rmdir "$peer_dir"' EXIT
  (cd environment && CGO_ENABLED=0 go test -c ./internal/transport -o "$peer_dir/peer")
  IDE_MUX_TEST_PEER="$peer_dir/peer" mvn -f server/pom.xml -q -pl platform/daemon-server -am \
    -Dtest=GoldenTest,SessionTest,SessionRevisionTest,SessionWireTest,ControlProtocolCodecTest,MuxIdeCrossLanguageTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
)
```

## 参考文档

- [Mux](../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[运行时与宿主能力设计](runtime-and-capabilities.md) · [Environment](README.md) · [系统设计](../system-design.md)
