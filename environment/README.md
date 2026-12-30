# Daemon

The Environment Daemon runs file, process, LSP and managed IDE capabilities on the host. It is assembled into the Daemon's Go executable, `kk-cli`, which also provides the host helper CLI; Java integration tests and E2E fixtures build that executable directly. The IDE extension is JavaScript under `ide-extension/`. Protocol and runtime contracts are shared with Studio through generated protocol code. Capability schemas are copied from the Java classpath resources; the Java consistency test requires the copies to match byte for byte.

## Development

Requirements: Go 1.27.4 and the [exact versions of `protoc` and `protoc-gen-go`](../docs/environment/spec.md#开发与跨语言验证) on `PATH`. CI compares generated Go files byte for byte, including version headers.

From the repository root, generate the Go protocol messages from the platform's single source schema:

```sh
environment/scripts/generate-protocol.sh
environment/scripts/check-generated.sh
```

Run the local checks used by CI:

```sh
cd environment
test -z "$(gofmt -l $(find . -name '*.go'))"
go vet ./...
go run honnef.co/go/tools/cmd/staticcheck@v0.8.2 ./...
CGO_ENABLED=0 go test ./...
```

The protocol tests cover all 32 binary fixtures (25 control envelopes, five Local Turn samples and two registration samples) under [`server/platform/daemon-server/src/main/protocol/golden/`](../server/platform/daemon-server/src/main/protocol/golden/). Linux/macOS CI additionally runs `go test -race ./...`. The six cross-compile targets in `daemon-ci.yml` are Linux amd64/arm64, macOS amd64/arm64, and Windows amd64/arm64; official release archives (`daemon-release.yml`) ship the five platforms with a managed code-server runtime (all except Windows arm64).

The release archive includes the Go executable `kk-cli`, the managed code-server runtime, the [Local Agent bridge](localagent-bridge/README.md), the IDE extension, and license notices. The Studio install command runs the official installer, which passes the one-time binding code on stdin to the staged `kk-cli daemon bind --studio <origin> --env <deploymentUUID>.<environmentId>` before publishing the program and starting the service. The bind command reads one line from non-terminal stdin or prompts without echo on a terminal. It refuses to rebind a running card; the installer stops the managed service first when reinstalling. Successful redemption invalidates the old registration credential. `kk-cli daemon start CARD` runs the Daemon while holding the per-card instance lock. Use the full selector (lowercase deployment UUID, a dot and a positive decimal Environment ID). An exact name or numeric ID alone must identify a single card. `--card-root <absolute-dir>` selects an alternate card store; `--runtime-dir <absolute-dir>` may follow the selector to locate the runtime distribution. State and configuration defaults are scoped to each card. OS services start the Daemon through `kk-cli daemon start` (directly on Windows, through the per-card managed launcher on Linux/macOS). The card layout uses private files and permissions; see [Environment Daemon](../docs/environment/README.md) and [installation and operation](../docs/operations/environment-daemon.md).

`internal/runtime` owns configuration readiness, heartbeats, capability invocation, cancellation/replay, result encoding, and host facts. Builtin shell commands run through `bash -lc` using the configured Bash executable or one found on the Daemon process `PATH`. Remote `env exec` takes an argument vector rather than a shell command string. Builtin shell and Local Agent executions use `kk-cli lsp` over authorized local Execution IPC, not Studio RPC. Host maintenance commands such as `kk-cli daemon check` and `kk-cli daemon ide-recovery` do not require an execution handle. See the [CLI reference](../docs/environment/kk-cli.md) for arguments and error handling.

### Managed language servers

Use `kk-cli lsp list` inside an active execution to check availability for this card and platform. Environment users may install a supported release with `kk-cli lsp install SERVER`; only the Environment owner may run `kk-cli lsp uninstall SERVER`. Studio does not send language-server configuration. The Daemon verifies the pinned archive digest and manages the installed files per card. Queries read files on disk, not unsaved Workbench drafts.

The [Linux amd64 integration check](../scripts/dev/verify/linux-lsp-interop.sh) exercises real TypeScript, Pyright, gopls and clangd packages in a temporary home. It requires Node 24 or later and Go. To reuse downloaded archives, set `KK_LSP_TEST_ARCHIVES` to their absolute directory; the digest checks still apply.

### Managed Explorer refresh

Successful built-in `write` and `edit` operations notify LSP and queue a coalesced Explorer refresh for each connected view whose workspace contains the resolved file path. The bridge sends only the fixed `refreshExplorer` operation. The extension calls `kk-studio.refreshExplorer` on managed Workbench builds that provide it; this refresh does not reveal the Explorer or save or reload documents. On builds without that command, automatic refresh is unavailable and the manual Explorer refresh still works. Bash and other external writes do not emit this notification.

## Package boundaries

| Package | Responsibility and boundary |
|---|---|
| `cmd/kk-cli` | Daemon executable entry point; dispatches host maintenance, Execution IPC, and internal helper commands and assembles the long-running Daemon. |
| `internal/ide` | Managed Workbench lifecycle and gateway; `documents` coordinates clients and `documentstore` owns shared drafts. |
| `internal/transport` | Noise IK control channel, peer relay/WebRTC transport, IDE data routing, and S3 presigned transfer clients. |
| `internal/coding` | Filesystem, search, image decoding, and command execution capabilities (`image`, `keylock`, `search` subpackages). |
| `internal/skillset` | Confined project skill discovery, bounded SKILL.md parsing and metadata validation. |
| `internal/skillstore` | Validates and replaces Studio skill packages in the current card, and removes interrupted staging directories. |
| `internal/hostmcp` | Host MCP runtime (stdio/HTTP) assembled from `lsp`, `native`, and `toolcli`. |
| `internal/lsp` | Managed releases, server discovery, pooled process sessions, local queries and file support reporting. |
| `internal/capability` | Capability registry, version negotiation, and stream dispatch above `runtime`, `mux`, and `protocol`. |
| `internal/runtime` | Session/capability orchestration, hot config, cancellation/replay, and host facts. |
| `internal/localagent` | Local Agent bridge supervision, per-turn ledger persistence, and reconnect reconciliation. |
| `internal/temp` | Managed workspace temp directory, 2 GiB quota reclamation, leases, and delete tombstones. |
| `internal/workspace` | Managed Git workspace creation, snapshots, inspection and rebuild. |
| `internal/update` | Managed online update transaction and rollback handoff. |
| `internal/card` | Environment card directory layout, bind-code redemption, and dual-lock (`install.lock` / `daemon.lock`) coordination. |
| `internal/config` | Startup configuration checks, environment snapshot validation, and daemon release version. |
| `internal/protocol` | Generated protobuf messages from `server/platform/daemon-server/src/main/protocol/*.proto`; never edit generated Go directly. |
| `internal/mux` | Zero-internal-dep bidirectional stream multiplexer and Noise IK encryption. |
| `internal/native` | Zero-internal-dep cross-platform process-tree supervision and private OS resources. |
| `internal/executionipc` | Zero-internal-dep `127.0.0.1` loopback HTTP/streaming boundary and short-lived bearer handles. |
| `internal/toolcli` | Zero-internal-dep MCP argument parsing and output formatting for Environment servers and personal plugins. |
| `internal/textcodec` | Zero-internal-dep text encoding detection and decoding (`utf-8`, `utf-16`, legacy charsets). |
| `internal/id` | Canonical positive decimal business IDs. |
| `internal/uuid` | Zero-internal-dep canonical UUID generation and validation. |
