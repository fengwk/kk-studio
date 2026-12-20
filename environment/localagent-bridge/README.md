# LocalAgent bridge

Build `dist/bridge.mjs` with `npm ci && npm run build` using Node 24. In a Daemon distribution the bundle lives at `runtime/localagent/bridge.mjs`. The Daemon checks the bundled code-server Node version first; if it is missing or older than Node 24, it checks `runtime/localagent/node` (`node.exe` on Windows). Each turn starts the bridge in its own native process scope. The bridge opens an isolated OAR session before submitting any input. Pass the previous `nativeSessionId` as-is to reopen that history. When `freshSessionInput` is supplied for a normal start, a failed resume open may fall back once to a fresh isolated session in the same supervised process scope; it submits the alternate input instead of the resume input. No failure during or after prompt dispatch can trigger a fallback. The caller supplies the authorized working directory, execution handle and IPC address. The daemon prepends the `kk-cli` directory to the currently applied Bash login `PATH` for both probes and new operations. It passes that `PATH` and the per-turn IPC address and handle to the native session. OAR uses the user's native CLI configuration. A CLI's login shell can reorder `PATH`; provide the absolute `kk-cli` path in that case.

The host reports logical end and invalidates the handle before it reports native scope settlement. After logical end the bridge disposes its OAR session and exits; the daemon waits for supervisor evidence, with bounded forced cleanup if needed. A failed convergence report is not proof of exit. The daemon caches each admitted ID and its plan fingerprint for its lifetime. Repeating the same start returns the original `Turn` and does not replace the stream observer; a conflicting plan is rejected. `Turn.Snapshot`, `LogicalDone`, `ExitDone` and `HandleValid` are the caller's state/authorization inputs. The Daemon service journals acceptance before invoking the host. It never replays pending input or answers on restart; an accepted launch can still lack a provable result. The bridge epoch and `seq` identify the native source; the separate `agent-turn` journal cursor is acknowledged only after Studio commits it. Session handoff is decided by Studio; an accepted abort does not imply exit.

Execution is enabled on Linux (native subreaper), Windows (Job Objects), and macOS. On macOS the native helper snapshots its descendants via sysctl every 200 ms and records each observed PID with its start time, including descendants that change session or process group. The helper waits for the original session and all recorded descendants to stop before it confirms scope exit. A detached descendant can escape observation if it loses its link to the tracked tree before any snapshot sees it (for example, by double-forking between snapshots). macOS exit evidence only covers the sampled scope and the original session.

## Stdio protocol

Use one UTF-8 JSON object per line on stdin/stdout. Stderr is for diagnostics. Every command has a positive numeric `id`, unique within the process. A duplicate stops the operation with `duplicate_command_id` without dispatching the duplicate. The first command also carries the daemon-generated `streamEpoch` and `plan`:

```json
{"type":"start","id":1,"streamEpoch":"unique-epoch","plan":{"turnId":"turn-id","runtime":"claude","cwd":"/absolute/path","nativeSessionId":"saved-native-id","input":"message"}}
```

- `runtime`: `claude`, `codex`, `opencode`, `pi` (native RPC), `antigravity`, `bottega`, `codebuddy`, `devin`, `dsh`, `factory`, `grok`, `kimi`, `muse`, `qwen`, or `qoder`. `model`, `effort`, `launchArgs`, `nativeAgent`, and `appendSystemPrompt` are optional. `launchArgs` are literal arguments subject to OAR's restrictions; `pi`, `dsh`, and `bottega` refuse them. The bridge maps `nativeAgent` to Claude's `--agent`; the other adapters refuse this option. `appendSystemPrompt` is appended after native instructions and is refused for `codebuddy` and `devin`, plus conditional runtimes whose installed version or protocol does not support it. Claude and Codex carry it across resume until compaction; Pi, DSH, Qwen, and Bottega resend it; Factory and Grok omit it on resume so the saved prompt remains active.
- `compact` is an alternate first command. It requires an existing `nativeSessionId` and no `input`. It invokes native manual compaction in an idle session; it does not send `/compact` as a message. Availability is checked on the opened session.
- `abort`, `steer` (`input`), and `answer` (`requestId`, `answer`) target the current session. An answer is `{"kind":"answered","answers":{"item-id":{"text":"reply"}}}` (or `selected` labels), or `{"kind":"declined"}`.

Stream frames have `type`, `streamEpoch` and a strictly increasing bridge `seq` starting at 1. A reopened session uses a new epoch. The nested OAR event `seq` is not a bridge cursor; multiple facts may share that OAR sequence.

| Frame | Payload and meaning |
| --- | --- |
| `session` | `nativeSessionId` and opened `capabilities` (`answer`, `steer`, `compact`). |
| `event` | `event`: attributed OAR event, e.g. `text_delta`, reasoning, tool lifecycle or a child turn ending. An OAR process-exit event is not a daemon scope-exit receipt. |
| `question` | `requestId`, `question.questions`: OAR's normalized items, including choice and sensitivity metadata. |
| `turn_ended` | `outcome`: the root native turn ended. It does not mean the process scope exited. |
| `compact_ended` | `outcome`: native compaction result; `completed` requires OAR's native evidence. |
| `input_handled` | `outcome`: native input disposition without a model turn. |
| `error` | `code` and optional `message` or `outcome`: the operation failed without a root native turn end. |

The bridge opens OAR sessions with `retainedBytes` set to 1 MiB: OAR trims older frame payloads after delivering complete records to live observers. The bridge charges all records against a 16 MiB turn budget (UTF-8 JSON bytes, excluding the OAR-managed native frame body, with a 1 KiB minimum per record). Tool events are charged before elision. The bridge projects the record that crosses the budget, emits `error` with `code: "record_budget_exceeded"`, and starts session disposal. This is not a process-exit receipt or an RSS limit.

Stdout frames are written in order and wait for `drain` when blocked. The bridge buffers up to 8 MiB (including pending stdout bytes) and 1,024 queued frames; overflow closes stdout and stops the operation rather than silently dropping stream events.

Control receipts are separate `{"type":"result","id":2,"outcome":{"kind":"accepted"}}` frames without stream cursors. The bridge passes through the OAR outcome (`kind`, `code`, `reason`) when a control call returns. Before invoking OAR, the bridge can reject a control with `not_active` or `unsupported`. If an OAR `abort`, `answerQuestion`, or `steer` call throws, the bridge returns `{"kind":"unknown","code":"operation_failed"}`: the command may already have reached the native CLI. Reconcile an unknown or lost receipt without resending the command.

Control receipts can arrive after logical end. In particular, accepting `abort` is not evidence of logical end or process exit. EOF without a terminal frame is a host failure; the supervisor reports exit separately.

`node dist/bridge.mjs --probe <runtime>` is a separate one-shot entry point covering all fifteen runtimes. It uses the same OAR installation checks as start and compact, including each runtime's discovery fallbacks. It returns an installation/version summary and version-based capability estimates without opening a session, checking authentication or testing a provider. The bundled Bottega CLI reports `version: "bundled-oar-0.155.4"`. Probe and open use the same SemVer comparison: build metadata does not affect precedence, and a prerelease is below its own release but can meet a lower release floor. Pi RPC, Antigravity, and Qoder require stable releases. OpenCode is checked within its supported major lines; v2 steering still needs the native handshake.

`node dist/bridge.mjs --inventory <runtime> <absolute-cwd> <kind>` queries one of `skills`, `models`, `commands`, `tools` or `mcpServers` on explicit request. Only display labels are returned, not credentials or plugin configuration. Native readers can load extensions and contact configured servers.

## Build and test

Use Node `v24.22.3` on `PATH`. From this directory run `npm ci --ignore-scripts`, `npm run build`, and `npm test`. The build pins OAR 0.155.4 from the npm registry and emits a standalone ESM file with the bundled package notices; when the optional Bottega package is present it also emits the separate `dist/bottega.cjs` CLI used for bundled Bottega turns. The bridge tests use OAR's scripted runtime and isolated fake executables. On Linux, from the `environment/` Go module root, set `KK_LOCALAGENT_TEST_NODE` to the absolute path of the same Node executable and run `CGO_ENABLED=0 go test ./internal/localagent/...`. The integration test copies the production bundle away from `node_modules` and uses an isolated fake CLI.
