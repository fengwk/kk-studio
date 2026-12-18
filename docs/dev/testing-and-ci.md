# 测试、E2E 与 CI

日常开发只需执行与本次改动直接相关的格式检查、定向编译与定向测试；全量验证、合并覆盖率与多平台构建由推送后的 GitHub CI 统一负责。本篇帮助你按改动意图快速选对检查命令。

```mermaid
---
title: 验证分级
---
flowchart TD
  Local["日常开发<br>格式 · 定向编译 · 定向单测"] --> Gates["仓库与契约门禁<br>结构 · 敏感数据<br>生成契约 · 离线 HTML"]
  Gates --> Matrix["专项与端到端验收<br>E2E · 跨语言 · 真实 IDE<br>性能 · 供应链"]
  Matrix --> CI["GitHub CI 全量验证与发布"]
```

## 按意图选择本地检查

| 意图 | 入口命令（需 `JAVA_HOME` 或 `JAVA_HOME_21` 指向 JDK 21） |
| --- | --- |
| Java 格式与 Checkstyle | `mvn -f server/pom.xml -B -ntp validate`（Spotless GJF `1.18.0` + Checkstyle，含测试源码） |
| 仅格式化本次改动 Java | `mvn -f server/pom.xml -B -ntp -pl <module> spotless:apply '-DspotlessFiles=<regex>'` |
| 定向测试与合并覆盖率 | `mvn -f server/pom.xml -B -ntp -pl <module> -am test -Dtest=<TestClass>`（ChatSpace 合并覆盖率见下方命令） |
| 构建发行 Fat JAR | [`scripts/dev/package-distribution.sh`](../../scripts/dev/package-distribution.sh) `[--clean]`（产出 `server/web/target/kk-studio-web-<version>.jar`） |
| 空库启动验收 | `mvn -f server/pom.xml -B -ntp -pl web -am test -Dtest=WebApplicationStartupSubprocessTest`（测 Fat JAR 追加 `-Dkkstudio.startup.test.jar=<abs jar>`） |
| Client Web 检查 | `npm --prefix client/web run test` / `lint` / `lint:css` / `typecheck` / `typecheck:test` / `build` / `coverage` / `test:browser` |
| 生成契约与能力门禁 | [`scripts/dev/verify/generated-contracts/check.sh`](../../scripts/dev/verify/generated-contracts/check.sh)（刷新执行 [`write.sh`](../../scripts/dev/verify/generated-contracts/write.sh)） |
| 仓库、敏感数据与文档 | `node scripts/dev/verify/repository/check.mjs` · `check-sensitive-data.mjs` · `check-version-alignment.mjs` · `node scripts/dev/docs/build-html.mjs` |

```bash
# ChatSpace 跨模块合并覆盖率门禁
mvn -f server/pom.xml -B -ntp -pl apps/chat-space \
  jacoco:merge@merge-chat-space-coverage jacoco:check@check-chat-space-merged-coverage
```

### 跨语言与真实 IDE 验收

- **Mux 跨语言互操作**：Daemon CI 的 `mux-interop` job 通过 [`./scripts/dev/verify/mux-interop.sh`](../../scripts/dev/verify/mux-interop.sh) 运行 Java↔Go 和 TypeScript↔Go 测试；本地也可直接运行该脚本。Relay 跨语言设置 `KK_RELAY_CROSS_LANGUAGE=1` 跑 `RelayBridgeCrossLanguageTest`，Temp 上传互操作设置 `KK_TEMP_INTEROP=1`。
- **IDE / 执行控制 / Local Turn 跨语言测试**：按需提供 `IDE_MUX_TEST_PEER`、`KK_EXECUTION_TEST_PEER` + `KK_EXECUTION_TEST_CLI` 或 `LOCAL_TURN_TEST_PEER` + `KK_LOCALAGENT_TEST_NODE` + `LOCAL_TURN_TEST_BRIDGE_DIR` 运行对应互通测试。
- **真实 code-server 端到端验收**：[`IdeProductionChainAcceptanceTest`](../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeProductionChainAcceptanceTest.java) 组合真实 Docker PostgreSQL、Go Daemon 与受管 code-server（默认跳过，须显式传参）：

```bash
mvn -f server/pom.xml -B -ntp -pl web -am test \
  -Dtest=IdeProductionChainAcceptanceTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dkk-studio.it.ide.node=<abs-node-24> \
  -Dkk-studio.it.ide.code-server-release=<abs-code-server-dir> \
  [-Dkk-studio.it.ide.playwright-module=<abs-playwright>] \
  [-Dkk-studio.it.ide.studio-ui=true] [-Dkk-studio.it.ide.studio-ui.lan-ipv4=<lan-ip>]
```

启用 `studio-ui=true` 前须先运行 `scripts/dev/package-distribution.sh` 构建前端并将 `server/web/target/classes/static/` 复制到 `server/web/target/test-classes/static/`。LAN 非安全源浏览器探针位于 [`scripts/dev/verify/l1-lan-probe/run.sh`](../../scripts/dev/verify/l1-lan-probe/run.sh)。

### Daemon 安装与发行归档回归

```bash
# Daemon 单测、扩展单测与安装器跨平台单测（Unix PTY 需 python3）
(cd environment && CGO_ENABLED=0 go test ./...)
node --test environment/ide-extension/extension.test.cjs
node --test scripts/daemon/tests/*.test.mjs

# 暂存并验收发行归档（code-server 4.150.0-kk.2 + Node 24.22.3，5 平台）
bash scripts/daemon/prepare-release.sh v<version> <os> <arch>
bash scripts/daemon/smoke-archive.sh <archive>
# 编译 Linux/amd64 A1 测试并验收两份同版本候选归档（需本地 Z0 镜像）
(cd environment && CGO_ENABLED=0 go test -c ./internal/localagent -o /tmp/localagent.test)
KK_LOCALAGENT_TEST_BINARY=/tmp/localagent.test \
  bash scripts/daemon/smoke-candidate.sh <candidate-1.tar.gz> <candidate-2.tar.gz>
```

推送 `v<version>` tag 触发 [`daemon-release.yml`](../../.github/workflows/daemon-release.yml) 时，工作流自动校验同提交 `main` 的 `docker-publish` 已整体成功，并以上一发布 tag 为基线运行 [`check-sensitive-history.mjs`](../../scripts/dev/verify/repository/check-sensitive-history.mjs)。

## E2E

端到端回归入口为 [`./scripts/dev/verify/e2e/run.sh`](../../scripts/dev/verify/e2e/run.sh)（用例清单以 `--list` / `--docs` 输出为准）：

```bash
./scripts/dev/verify/e2e/run.sh                      # 默认：仅无费用 L1 API 用例（独立临时栈，退出清理）
./scripts/dev/verify/e2e/run.sh --list               # 列出全部 API 用例
./scripts/dev/verify/e2e/run.sh --docs               # 打印每个用例的验收说明
./scripts/dev/verify/e2e/run.sh --only <case_id>     # 运行指定用例
```

- **显式能力开关**：默认不调用付费模型；真实模型、工具、分支、双节点与 UI 均须显式开启：
  - 模型与工具：`--rebuild`、`--real`、`--real-model <google_gemini|openai_responses|minimax_anthropic|deepseek_chat>`、`--with-tools`、`--with-branch`；
  - 产品与分布式：`--with-canvas-storage`、`--with-canvas-function`、`--distributed`（双节点零直连网络栈，脚本 [`distributed.sh`](../../scripts/dev/verify/e2e/distributed.sh)）、`--ui`、`--level L1..L5`、`--results-only`。
- **端口、报告与凭据**：默认端口 `18081` / `5173`，工作目录 `runtime/e2e`，最新报告写入 `reports/e2e/latest/report.md`；真实模型凭据经 `TEST_*` 环境变量传入（查看清单：`node scripts/dev/verify/e2e/sync-provider-credentials.mjs --list-env`）。
- **其他专项烟测**：离线隔离栈见 [`offline-workspace.sh`](../../scripts/dev/verify/smoke/offline-workspace.sh)。Anthropic 缓存真机探针跑 `AnthropicHistoryCacheLiveProbeTest`（需 `KK_STUDIO_REAL_CACHE_PROBE=true`），Seedance prepare-only 入口见 [`deploy/test/README.md`](../../deploy/test/README.md#真实-seedance-prepare-only-边界)。

## 可靠性、性能与供应链验证

- **确定性可靠性回归**：[`./scripts/dev/verify/reliability/regression.sh`](../../scripts/dev/verify/reliability/regression.sh) `--iterations 1..100`（默认 3，覆盖 4 模块 17 个核心测试类，自动优先 `JAVA_HOME_21` 并回退 `JAVA_HOME`）。
- **App + Daemon 可靠性栈**：[`./scripts/dev/verify/reliability/stack.sh`](../../scripts/dev/verify/reliability/stack.sh) 启停隔离栈，配合 [`run-agent-matrix.mjs`](../../scripts/dev/verify/reliability/run-agent-matrix.mjs)（`--max-cost-usd 0..5`）与 [`reassess-agent-run.mjs`](../../scripts/dev/verify/reliability/reassess-agent-run.mjs) 评估真实 Agent 可靠性。
- **离线性能基线**：[`scripts/dev/verify/performance/run.sh`](../../scripts/dev/verify/performance/run.sh)（默认 10 秒，自动清理栈），三项门槛：`health`（c=16, p95 ≤ 250ms, ≥ 50 RPS）、`catalog`（c=16, p95 ≤ 500ms, ≥ 25 RPS）、`canvas`（c=4, p95 ≤ 1500ms, ≥ 5 RPS）。
- **供应链安全门禁**：[`scripts/dev/verify/supply-chain/run.sh`](../../scripts/dev/verify/supply-chain/run.sh) `{sbom|audit|image|all|test}`，组合 CycloneDX `2.9.3`、OWASP Dependency-Check `13.0.0`（`failBuildOnCVSS=0`）与 Trivy `0.74.0`（拦截 `HIGH,CRITICAL` 零白名单）。

## CI 流水线与报告目录

工作流位于 [`.github/workflows`](../../.github/workflows)：

| 触发源 | 执行范围 | 产物 |
| --- | --- | --- |
| **`main` push** | preflight + 8 Java 测试分片（[`plan-java-shards.mjs`](../../scripts/dev/ci/plan-java-shards.mjs)）+ 发行包门禁（`runtime/cache/ide-static` 缓存 + `package-distribution.sh --all-modules` + 合并覆盖率 + Fat JAR 启动烟测）+ Client Web + 2 Playwright 分片 + Daemon CI + 5 平台归档构建/烟测 + Docker 发布 | `:main` 与 commit SHA 镜像、应用归档（保留 1 天）与 Daemon 发布归档（保留 30 天） |
| **PR → `main` / `dev`** | preflight + Java 分片 + 发行包门禁（不推送镜像或发布物） | 验证通过状态 |
| **`dev` push** | 基础 preflight + 源码构建 `:dev`；手动触发全量：`gh workflow run docker-publish.yml --ref dev -f validate_only=true` | `:dev` 镜像 |

[`daemon-ci.yml`](../../.github/workflows/daemon-ci.yml) 的 `quality` job 同时运行工作流 Action 完整 SHA 固定检查和工作流验证门禁测试。

所有本地验证报告统一写入被 gitignore 的 `reports/`（含 `reports/e2e/`、`reports/reliability/`、`reports/performance/`、`reports/supply-chain/` 与离线文档 `reports/docs/`）。

## 参考文档

- [脚本入口索引](../../scripts/README.md)：仓库内开发、验证、发布与运维脚本的入口索引

---

上级：[开发者手册](README.md) · [系统设计](../system-design.md)
