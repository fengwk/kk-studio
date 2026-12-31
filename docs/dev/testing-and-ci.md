# 测试、E2E 与 CI

先问：哪一层测试就能发现这次修改可能引入的错误？本地先跑对应的定向测试；涉及跨端协作，再按缺少的证据补测。持续集成（CI）负责合并覆盖率和多平台构建，**`dev` 推送成功不代表全量验证通过**。

```mermaid
---
title: 测试选择
---
flowchart TD
  A["定向测试后还要验证什么？"] -->|协议| B["跨语言互操作"]
  A -->|用户操作| C["端到端测试"]
  A -->|安装与更新| D["原生平台归档烟测"]
  C -->|页面操作| E["单实例浏览器"]
  C -->|切换与接管| F["双节点故障恢复"]
```

端到端测试（E2E）可以运行真实节点却使用受控模型。只有需要验证供应商实际响应时才选择付费探针，先确认调用授权和预算。

## 静态质量与依赖审计

CI 对前端运行 `npm --prefix client/web run lint:unused`。Knip 排除生成的 API 文件，纳入单元测试、浏览器测试与脚本入口；`go`、`esbuild` 是外部二进制，`@bufbuild/protoc-gen-es` 由仓库生成脚本调用。

`bash scripts/dev/verify/supply-chain/audit.sh npm` 仅审计前端与 localagent-bridge，包含开发依赖，漏洞阈值为 low，不执行 Maven。Docker 工作流在推送和 PR 时运行此门禁。

Daemon quality job 运行 `node scripts/dev/verify/repository/deadcode.mjs`，固定使用 x/tools v0.52.0，在 Linux、macOS、Windows 目标上分析生产入口。唯一允许项是 JSON 反射调用的 `SymbolKind.UnmarshalJSON`；其他发现均失败。

## 按意图选择本地检查

以下 Maven 命令假设 `JAVA_HOME_21` 指向 JDK 21。替换尖括号中的模块名、测试类和文件匹配规则。`-am` 会同时构建上游模块，若指定的测试类只在目标模块内，可加 `-Dsurefire.failIfNoSpecifiedTests=false`，并确认目标模块实际执行了指定测试。

| 意图 | 入口命令 |
| --- | --- |
| Java 格式与 Checkstyle | `env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp validate`（Spotless GJF `1.18.0` + Checkstyle，含测试源码） |
| 仅格式化本次改动 Java | `env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp -pl <module> spotless:apply '-DspotlessFiles=<regex>'` |
| 定向测试 | `env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp -pl <module> -am test -Dtest=<TestClass> -Dsurefire.failIfNoSpecifiedTests=false`（允许依赖模块无匹配项，须核对目标类实际执行；Studio 合并覆盖率见下方命令） |
| 构建发行 Fat JAR | [`scripts/dev/package-distribution.sh`](../../scripts/dev/package-distribution.sh) `[--clean]`（产出 `server/web/target/kk-studio-web-<version>.jar`） |
| 空库启动验收 | `env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp -pl web -am test -Dtest=WebApplicationStartupSubprocessTest -Dsurefire.failIfNoSpecifiedTests=false`（测 Fat JAR 追加 `-Dkkstudio.startup.test.jar=<abs jar>`） |
| Client Web 检查 | `npm --prefix client/web run test` / `lint` / `lint:css` / `typecheck` / `typecheck:test` / `build` / `coverage` / `test:browser` |
| 生成契约与能力门禁 | [`scripts/dev/verify/generated-contracts/check.sh`](../../scripts/dev/verify/generated-contracts/check.sh)（刷新执行 [`write.sh`](../../scripts/dev/verify/generated-contracts/write.sh)） |
| 文档内容与离线导航 | `node scripts/dev/verify/repository/check.mjs`、`node scripts/dev/docs/build-html.mjs` |
| 仓库脚本与部署 mock 测试 | `bash scripts/dev/ci/test-scripts.sh`（与 `repository_tests` 共用入口；本地需准备 Node 24、Go、JDK 21、Maven 和 PostgreSQL 17+ 客户端） |
| HTML 生成脚本 | `node --test scripts/dev/verify/repository/tests/build-html.test.mjs` |
| 敏感数据与版本 | `node scripts/dev/verify/repository/check-sensitive-data.mjs`、`node scripts/dev/verify/repository/check-version-alignment.mjs` |

**排查覆盖率失败**：先查失败模块的 POM，例如 [Harness Runtime](../../server/harness/runtime/pom.xml) 和 [Builtin Agent](../../server/harness/agent-builtin/pom.xml) 用 JaCoCo 对列出的关键类逐类要求行覆盖率至少 90%，不是模块平均值。下面的命令只合并并检查已有执行数据，不会运行测试；须有同一版本的 `server/studio/target/jacoco.exec`、`server/web/target/jacoco.exec` 和对应编译产物。[Studio POM](../../server/studio/pom.xml) 对列入检查的类逐类要求行覆盖率至少 90%。

```bash
# Studio 跨模块合并覆盖率门禁
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp -pl studio \
  jacoco:merge@merge-studio-coverage jacoco:check@check-studio-merged-coverage
```

### 启动与打包回归

- **Compose 健康检查**：用 `docker compose version --short` 核对版本。本项 CI 单独使用 Compose 5.8.1，避免旧版在[等待超时时误报成功](https://github.com/docker/compose/pull/14105)。本机缓存 `node:24.21.0-bookworm-slim` 后执行 `node --test deploy/local/test-wait.mjs`。独立测试栈先返回 503，确认 `up --wait` 超时，再放行并确认健康。它不启动真实部署，也不验证发行镜像的探针继承。
- **发行包资源**：全量 CI 在启动验证后，将同一提交解到临时目录，再执行 `node --test server/web/src/test/distribution.test.mjs`。本机也要在独立检出中运行，设置 `JAVA_HOME` 为 JDK 21，并预先备齐离线 Maven 依赖。测试会替换该目录下的打包产物，不能与交付 JAR 共用目录。即使命中缓存戳，当前 IDE 版本缺少非空的 `workbench.js`、`workbench.css` 或 `nls.messages.js`，Maven 也会拒绝打包。

### 跨语言与真实 IDE 验收

- **Mux 跨语言互操作**：Daemon CI 的 `mux-interop` job 通过 [`./scripts/dev/verify/mux-interop.sh`](../../scripts/dev/verify/mux-interop.sh) 运行 Java↔Go 和 TypeScript↔Go 测试；本地也可直接运行该脚本。该脚本还强制设置 `KK_TEMP_INTEROP=1 KK_RTC_INTEROP=1` 运行 `TempFileRelayPostgresIntegrationTest`，由 Java 驱动 TypeScript 的在线、移除、离线、过期和 RTC 阶段。需要 Go、Node 24、Docker PostgreSQL 和 Playwright Chromium；缺少前置条件会失败，不会跳过。普通 Java 分片保留环境门控，避免重复执行浏览器链路。RTC 使用回环 STUN 地址启用 P2P 配置，以本机 ICE host candidate 建连，不依赖公共 STUN 服务。
- **Linux amd64 语言服务**：`daemon-ci / production-interop` 使用 [`linux-lsp-interop.sh`](../../scripts/dev/verify/linux-lsp-interop.sh) 下载 Daemon 清单指定的四份归档，按清单摘要校验，在隔离目录中安装、查询跨文件定义和工作区符号，再卸载。可把 `KK_LSP_TEST_ARCHIVES` 指向已下载归档的绝对目录，缓存文件同样要校验。需要 Node 24 和 Go 1.27.4。受管 TypeScript 在新装和重开后均直接从入口文件首次定位未打开的定义文件，并检查删除文件后的符号查询、进程复用和退出。
- **IDE / 执行控制 / Local Turn 生产链**：`daemon-ci / production-interop` 运行 [`production-interop.sh`](../../scripts/dev/verify/production-interop.sh)，构建 Go transport peer、CLI peer、CLI 和锁定的 LocalAgent bridge；显式设置 `IDE_MUX_TEST_PEER`、`KK_EXECUTION_TEST_PEER`、`KK_EXECUTION_TEST_CLI`、`LOCAL_TURN_TEST_PEER`、`KK_LOCALAGENT_TEST_NODE`、`LOCAL_TURN_TEST_BRIDGE_DIR` 和 `KK_LOCALAGENT_PRODUCTION_TEST=1`，执行跨语言调用、真实本地回合、子桥关闭时取消暂留的答复、后台任务停止、启动拒绝和账号撤销重连测试。该脚本还运行 Node bridge 集成测试。code-server 按 [`runtime-manifest.json`](../../environment/runtime-manifest.json) 下载并核对 SHA256、应用发行时相同的受管主题并准备核心静态资源后执行真实 IDE、跨节点 owner handoff、连接终止、租约过期和 Studio UI 验收。缺少工具或归档时直接失败。脚本固定使用 Linux amd64 运行时。在该平台另备 Python 3.10+、curl、tar 和 `sha256sum` 后复现：`env JAVA_HOME="$JAVA_HOME_21" bash scripts/dev/verify/production-interop.sh`。

#### 生产链要核对哪些结果

Local Turn 的跨环境 COPY 撤权验收保持 relay 数据暂停，并在释放数据前等待目标 Daemon 的真实 `FAILED` 回执将退出事实确认为 `REMOTE_ACKNOWLEDGED`。访问撤销标记与退出证据独立，不能用数据暂停推断退出状态仍为 `UNCONFIRMED`。测试继续核对撤权标记保留、暂存文件清除、目标文件未发布，以及原 Local 回合仍具备执行资格。

[`IdeSharedDocumentsProductionChainAcceptanceTest`](../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeSharedDocumentsProductionChainAcceptanceTest.java) 使用共享数据库的两个 Jetty 节点。环境所有者在 A、由其直接共享环境的用户在 B 分别登录、建立事件连接。两个工作台的开窗 HTTP 和 IDE 动态流都经过 A；A 经集群 TLS 向 B 认领受邀用户的开窗意图。测试核对事件连接、视图绑定、Daemon 重启前后的归属节点，再比对两个独立 Chromium 工作台对同一文件的编辑结果。验证共享草稿先于通知落盘，两人分别撤销与重做时保留对方的修改，保存前宿主文件不变，受邀用户显式保存保留 BOM。再次编辑并关闭两个工作台后，用原卡片重启 Daemon，在第三个工作台从未保存入口取回草稿并保存。测试还从 IDE 独立源读取差异模块，与发行包逐字节核对。

[`SpaceCollaborationAcceptanceTest`](../../server/web/src/test/java/fun/fengwk/kkstudio/web/events/SpaceCollaborationAcceptanceTest.java) 使用打包 SPA、共享数据库的两个 Jetty 节点、两个账号和三个独立 Chromium 上下文。它核对事件节点身份、跨节点增量、编辑冲突、同一账号多端在线、断网换节点和撤权。另由 `SpaceDeploymentIsolationAcceptanceTest` 在同源浏览器中切换两套独立数据库，检查同号用户与空间的本地状态互不覆盖。

生产链脚本将 Studio SPA 构建到独立临时目录，通过 `kk-studio.it.ide.studio-dist` 激活 Maven 测试资源配置，排除回退首页并将真实 SPA 复制到测试类路径，保留正常 `test` 生命周期。脚本逐字节比对本次构建和测试类路径中的 `index.html`。两组 Maven 测试分别用本轮唯一后缀核对 Surefire 报告；选中的类或指定方法必须实际执行，缺失、空报告、跳过、失败或异常均阻断验证。失败时，job 上传三类 IDE records 目录及 Surefire 报告到 `production-interop-diagnostics`，保留浏览器错误、截图、trace 和 Daemon 日志。

#### 单独复现真实 code-server 验收

[`IdeProductionChainAcceptanceTest`](../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeProductionChainAcceptanceTest.java) 组合真实 Docker PostgreSQL、Go Daemon 与受管 code-server（CI 由上述脚本配置，本地单独执行须显式传参）：

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp -pl web -am test \
  -Dtest=IdeProductionChainAcceptanceTest,IdeSharedDocumentsProductionChainAcceptanceTest,IdeLeaseExpiryAcceptanceTest -Dsurefire.failIfNoSpecifiedTests=false \
  -DforkCount=2 -Dsurefire.runOrder=alphabetical -Dkk-studio.it.ide.lease-expiry=true \
  -Dkk-studio.it.ide.node=<abs-node-24> \
  -Dkk-studio.it.ide.code-server-release=<abs-code-server-dir> \
  -Dkk-studio.it.ide.playwright-module=<abs-playwright> \
  [-Dkk-studio.it.ide.studio-ui=true -Dkk-studio.it.ide.studio-dist=<abs-spa-dir>] [-Dkk-studio.it.ide.studio-ui.lan-ipv4=<lan-ip>]
```

[`IdeLeaseExpiryAcceptanceTest`](../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeLeaseExpiryAcceptanceTest.java) 需要 Playwright 和 `kk-studio.it.ide.lease-expiry=true`。它等待 10 分钟租约实际到期。看到草稿备份后，先等 Owner 的周期快照不再将原视图标为 `OPEN`，再用同一代 Daemon 的 `LIST_VIEWS` 确认视图已删除。只看到 `CLOSING` 不算释放。最后核对备份内容、旧 Cookie 请求返回 `401`、恢复旧视图返回 `409 VIEW_GONE`。生产互操作脚本在 IDE 和目录协作联合验收中使用两个 Surefire JVM，按类名字母序尽早启动租约测试。每个 JVM 使用独立的 PostgreSQL 容器；同一 JVM 内的用例会重建共享 Schema，因此按顺序运行。

单独运行时也要按脚本准备受管主题、Chromium 和 `server/web/target/test-classes/ide-static/`。启用 `studio-ui=true` 时先用 `npm --prefix client/web run build -- --outDir <abs-spa-dir>` 构建前端，再将该目录传给 `studio-dist`，由 Maven 复制到测试类路径。LAN 非安全源浏览器探针位于 [`scripts/dev/verify/l1-lan-probe/run.sh`](../../scripts/dev/verify/l1-lan-probe/run.sh)。

### Anthropic 付费手工探针

这两项探针会调用真实模型，不进入 CI。先通过本机安全环境注入 `TEST_ANTHROPIC_BASE_URL`、`TEST_ANTHROPIC_API_KEY`，不要把密钥写入命令或日志。

```bash
env JAVA_HOME="$JAVA_HOME_21" KK_STUDIO_REAL_CACHE_PROBE=true \
  mvn -f server/pom.xml -B -ntp -pl harness/model -am test \
  -Dtest=AnthropicHistoryCacheLiveProbeTest -Dsurefire.failIfNoSpecifiedTests=false
env JAVA_HOME="$JAVA_HOME_21" KK_STUDIO_REAL_BETA_PROBE=true \
  mvn -f server/pom.xml -B -ntp -pl harness/model -am test \
  -Dtest=AnthropicCapabilityBetaLiveProbeTest -Dsurefire.failIfNoSpecifiedTests=false
```

### Daemon 安装与发行归档回归

```bash
# Daemon 单测、扩展单测与安装器跨平台单测（Unix PTY 需 python3）
(cd environment && CGO_ENABLED=0 go test ./...)
node --test environment/ide-extension/extension.test.cjs
node --test scripts/daemon/tests/*.test.mjs

# 暂存并验收发行归档（需 GNU tar；code-server 和 Node 版本见 environment/runtime-manifest.json）
bash scripts/daemon/prepare-release.sh v<version> <os> <arch>
bash scripts/daemon/smoke-archive.sh <archive>
# Linux/amd64：用两份不同版本的候选归档验证安装和更新（需本地 Z0 镜像）
(cd environment && CGO_ENABLED=0 go test -c ./internal/localagent -o /tmp/localagent.test)
KK_LOCALAGENT_TEST_BINARY=/tmp/localagent.test \
  bash scripts/daemon/smoke-candidate.sh <old-candidate.tar.gz> <new-candidate.tar.gz>
```

[Go 测试报告校验](../../scripts/daemon/go-test-json.mjs)分别统计通过和跳过的用例（含子测试）。Windows 要求安装目录权限与程序快照、PowerShell 7 恢复入口、进程句柄等待顺序以及两项环境变量过滤测试各通过一次，缺项、跳过或重复均失败。失败时报告包名、失败或未结束的顶层测试名和可提取的 Go 源文件或 Windows 安装脚本的文件名与行号，不输出绝对路径、子用例参数或测试正文。

完整流水线在五个平台分别烟测同一提交的正式暂存包。macOS amd64 使用 `macos-15-intel`，arm64 使用 `macos-26`。macOS arm64 还使用镜像预装的 `gtar` 作为 `tar`，独立交叉打包 Linux arm64，检查摘要及 CLI、Node 的 ELF 架构，不执行目标程序，不将交叉测试包用于发布。Windows 以实包在临时目录测试新装和从合成旧程序升级，核对版本、文件权限、旧快照与事务记录，同时验证 PowerShell 7 能定位 Windows PowerShell 5.1。该沙箱不绑定环境或注册系统任务。

#### 从归档到正式发布

先确认同提交的 `main` **push** 工作流和其中的镜像发布任务均成功。手动验证产生的归档不能代替这项证据。推送 `v<version>` tag 触发 [`daemon-release.yml`](../../.github/workflows/daemon-release.yml) 时，两项只读检查并行执行：一项确认同提交 `main` 的 `docker-publish` 已整体成功，并核对该次构建的五个平台归档及摘要；另一项以上一发布 tag（首个发布使用固定基线提交）为基线运行 [`check-sensitive-history.mjs`](../../scripts/dev/verify/repository/check-sensitive-history.mjs)。两项都通过后才发布；手动触发只验证。

发布任务重新校验摘要。新建 Release 时先创建草稿；已有草稿只补传缺失资产。资产重名、多出未声明文件、摘要缺失或不符都会阻止发布。已公开的 Release 必须资产齐全且匹配，重跑不会修改它。

### 浏览器门控

`docker-publish / frontend_browser` 的两个分片设置 `KK_COMPOSER_CONTROLS_SHOTS_DIR`、`KK_MUTATION_SHOTS_DIR`，执行控件行和 mutation review 双语截图矩阵，产物归入 `reports/browser/`。Go 的 `TestWebRTCBrowserPeer` 由同一 job 的 `webrtc-mux.pw.ts` 子进程启用；普通 Go 平台矩阵不单独运行这个浏览器夹具。Windows 专属安装命令测试由 `daemon-ci / test (windows-latest)` 执行；POSIX 安装命令测试由 `docker-publish / frontend_coverage` 执行。

## E2E

跨端改动按[端到端验收矩阵](distributed-e2e.md)选择拓扑、故障注入点与业务断言。单节点 UI、跨节点协议、独立部署和原生平台验证不能相互替代。

单实例先准备 JDK 21、Maven、Node 24、npm、curl、lsof 和 Docker Compose，运行 `npm --prefix client/web ci` 安装前端依赖。启动 Daemon 另需 Go 1.27.4，页面用例还需 Playwright Chromium。端到端回归入口为 [`./scripts/dev/verify/e2e/run.sh`](../../scripts/dev/verify/e2e/run.sh)（API 用例清单以 `--list` / `--docs` 输出为准）：

```bash
./scripts/dev/verify/e2e/run.sh                      # 默认：仅无费用 L1 API 用例（独立临时栈，退出清理）
./scripts/dev/verify/e2e/run.sh --list               # 列出全部 API 用例
./scripts/dev/verify/e2e/run.sh --docs               # 打印 API 矩阵的验收说明
./scripts/dev/verify/e2e/run.sh --with-tools --only crud.space.directory_and_branch_deletion
./scripts/dev/verify/e2e/run.sh --ui --only ui.environments.page_loads
```

### 按用例复现

1. **找 ID**。`--list` 和 `--docs` 不启动栈，列的是 [API 矩阵](../../scripts/dev/verify/e2e/run-matrix.mjs)注册的全部用例，不是本次筛选结果。页面用例查 [UI 入口](../../scripts/dev/verify/e2e/ui-smoke.mjs)和 [Composer 矩阵](../../scripts/dev/verify/e2e/ui/composer-matrix.mjs)。
2. **满足条件再筛选**。`--only` 和 `--level`（`L1` 至 `L5`）可重复指定，API 用例须同时满足 ID、级别和 `requires`。级别不会启用能力。`--level` 不筛 UI；指定 `--only` 后，只有包含 `ui.` 前缀的 ID 且加 `--ui` 才运行页面用例。只选 UI 时 API 入口仍负责建报告。
3. **确认运行的是当前代码**。单实例默认复用已有后端 JAR，修改 Java 后加 `--rebuild`；`--ui` 用 Vite 构建并预览独立的生产产物，不走热更新。
4. **核对本轮报告**。优先查看本次输出的运行目录。UI 结果写入同一目录后再发布 `latest`，发布时独占报告锁，争用时报错。`LATEST_RUN.txt` 首行只指向最近发布的目录；`summary.json` 统计 API，`ui-summary.json` 统计页面用例。UI 结果从 `ui-report.md` 追加到 `report.md`。选择或启动失败可能没生成新报告，不要用旧 `latest` 判定通过。

上面的[目录与分支删除用例](../../scripts/dev/verify/e2e/cases/crud.mjs)虽为 L1，却要求 `--with-tools`：它需要就绪环境创建会话，不发消息。按以下顺序核对拒绝原因及目录变化，跨节点页面同步另测：

- 成员按旧名称改名或按旧位置移动会话得到 `409 DIRECTORY_CHANGED`，回读仍是新名称和新位置。删除非空文件夹得到 `409 FOLDER_NOT_EMPTY`。
- 成员删除空间或分支得到 `403 SPACE_OWNER_REQUIRED`。所有者删空间时名称错误得到 `400 validation`，名称正确但空间非空得到 `409 SPACE_NOT_EMPTY`。
- 仅剩一个公开分支时，所有者传 `lastBranch=false` 得到 `409 BRANCH_SCOPE_CHANGED`，确认名错误得到 `400 validation`，拒绝后会话仍在。按 `会话名/分支名` 和 `lastBranch=true` 确认删除返回 `204`，回读会话已消失，成员可删除空文件夹（`204`）。

系统设置用例会写入并恢复所测字段，运行时须独占测试实例的这些字段。恢复前重读当前版本，保留本例未修改的设置。

### 选择运行环境

- **付费调用**：`--real` 默认启用全部真实模型，`--real-model` 限定一个模型（`google_gemini`、`openai_responses`、`minimax_anthropic` 或 `deepseek_chat`）。**`--real-model` 和 `--with-branch` 都隐含 `--real`**。所选 Provider 的 URL 和密钥必须成对非空。`--results-only` 仅用于真实模型单实例测试，要求前后端均使用脚本启动的 `127.0.0.1` 地址，报告只保留结果与耗时。
- **执行环境与存储**：真实模型、`--ui` 或 `--with-tools` 都会启动 Daemon。工具用例需 `--with-tools`，依赖存储的真实用例另加 `--with-storage`，默认 L1 Blob 用例不需要该开关。
- **双节点**：`--distributed` 使用[独立容器栈](../../scripts/dev/verify/e2e/distributed.sh)，默认应用端口 `18082`、`18083`，退出时清理数据卷。并行运行要为 `DISTRIBUTED_PROJECT_NAME`、应用与 Daemon 镜像名以及所有宿主端口指定独立值。不能与真实模型、工具、分支、存储或 UI 开关组合。
- **端口、报告与凭据**：默认端口 `18081` / `5173`，工作目录 `runtime/e2e`，最新报告写入 `reports/e2e/latest/report.md`；真实模型凭据经 `TEST_*` 环境变量传入（查看清单：`node scripts/dev/verify/e2e/sync-provider-credentials.mjs --list-env`）。
- **其他专项烟测**：离线隔离栈见 [`offline-workspace.sh`](../../scripts/dev/verify/smoke/offline-workspace.sh)。`--with-app` 检查部署身份、Blob、OpenCLI 和无版本目录。`--with-session` 还需要本次隔离部署中已绑定的 READY 环境和可用的 `/workspace`。Anthropic 缓存真机探针跑 `AnthropicHistoryCacheLiveProbeTest`（需 `KK_STUDIO_REAL_CACHE_PROBE=true`）。

## 可靠性、性能与供应链验证

### 先分清可靠性回归和付费评测

**确定性可靠性回归**：[`./scripts/dev/verify/reliability/regression.sh`](../../scripts/dev/verify/reliability/regression.sh) `--iterations 1..100`（覆盖模块与测试类清单以脚本 `TARGET_MODULES`、`TARGET_FQCNS` 为准，自动优先 `JAVA_HOME_21` 并回退 `JAVA_HOME`）。
默认 3 轮，不调用真实模型。需 Maven、realpath、setsid、Docker 及能导入 `xml.etree.ElementTree` 的 Python 3。检查本轮 `summary.json`；目标类的 Surefire 报告缺失、计数不符或全部跳过均不能证明已执行。

**真实 Agent 评测会计费**。`--base-url` 只接受 HTTP(S) 源地址，可带末尾 `/`，不接受凭据、路径前缀、查询或片段。先用 `node scripts/dev/verify/reliability/run-agent-matrix.mjs --list` 离线选例，再按[隔离栈说明](../../deploy/test/README.md)启动、同步凭据并准备两个工作树快照。

[评测入口](../../scripts/dev/verify/reliability/run-agent-matrix.mjs)登录后先核对 [矩阵](../../scripts/dev/verify/reliability/matrix.mjs)要求：`minimax` 已配置，`MiniMax-M2.7` 和 `MiniMax-M3-Responses` 都支持工具、推理和 `high` 变体，目标环境为 `READY`，工具目录包含 `read/write/edit/shell/grep/find` 且环境启用了对应能力。`--only` 不缩小这组预检。

`--max-cost-usd` 范围 0 至 5，默认 5 美元。费用上限在每个用例开始前检查，不能截断已发出的付费请求。累计费用达到上限或已启动的回合缺少可信费用记录时，跳过后续用例。[`reassess-agent-run.mjs`](../../scripts/dev/verify/reliability/reassess-agent-run.mjs) 离线重评已归档 trace，先读完本轮输入并计算所有结果，再写回各例和发布最新报告。

`pi-base` 调查要求引用 `escapedRoot` 计算、`fdPattern` 赋值和相对路径表达式，解释搜索根里的通配符为何只按字面量匹配。隔离命令超时后，即使子进程处理终止信号并正常退出，也以 124 记录超时。

### 性能与供应链专项

- **离线性能基线**：[`scripts/dev/verify/performance/run.sh`](../../scripts/dev/verify/performance/run.sh) 只使用空项目，退出时清理本次栈和卷。可用 `OFFLINE_TEST_PROJECT_NAME` 选择独立项目；端口固定为 `18088`、`15432`、`19000`、`18089`，不要与使用相同端口的栈并行。覆盖 `health`、`catalog` 与 `folder`（文件夹创建事务）三个场景，并发、p95、吞吐、最小样本数与零错误门槛以 [`runner.mjs`](../../scripts/dev/verify/performance/runner.mjs) 的 `THRESHOLDS` 与 `SCENARIOS` 为准。基线 dev 库默认无模型数据，`catalog` 在空目录时只测认证后模型列表查询与空数组响应序列化，不覆盖非空 Model DTO 序列化（压测报告同步注明）；模型和文件夹的 `id` 必须是规范正十进制字符串，文件夹创建响应只有 `{id}`，不读写目录版本。
- **供应链安全门禁**：[`scripts/dev/verify/supply-chain/run.sh`](../../scripts/dev/verify/supply-chain/run.sh) `{sbom|audit|image|all|test}`，组合 CycloneDX `2.9.3`、OWASP Dependency-Check `13.0.0`（`failBuildOnCVSS=0`）与 Trivy `0.74.0`（拦截 `HIGH,CRITICAL` 零白名单）。`audit` 对 Client Web 与随 Daemon 分发的 [LocalAgent Bridge](../../environment/localagent-bridge/package.json) 分别执行 npm 审计（含开发依赖，`--audit-level=low`），任一项目命中漏洞或审计失败均阻断门禁；桥接程序报告位于 `bridge-audit/audit.json`，日志位于 `logs/bridge-npm-audit.log`。

`image` 和 `all` 先检查 Docker。镜像元数据、冒烟运行和扫描使用本次构建输出的镜像 ID，不按可变化的标签查找。SBOM 同时校验 CycloneDX 标识、规范版本、文档版本和组件数组。发布最新报告时先暂存副本和指针，再更换旧视图；`LATEST_RUN.txt` 不能是目录。

## CI 流水线与报告目录

[镜像工作流](../../.github/workflows/docker-publish.yml)按触发方式选择验证范围。`preflight` 检查项目版本、仓库结构、敏感数据、本地运行时类型与数据库约束、能力 Schema 和能力版本。真实付费模型和完整 UI 端到端验收需要单独运行。

只验证 `dev`：`gh workflow run docker-publish.yml --ref dev -f validate_only=true`。在 Actions 中核对目标提交和各任务结果，触发成功不等于测试通过。

**手动触发默认会尝试发布镜像**，只验证时必须显式设置 `validate_only=true`。发布只接受 `main`、`dev`。同一 Git 引用的验证与发布分组运行，同组新运行会取消进行中的任务。

| 触发源 | 执行范围 | 产物 |
| --- | --- | --- |
| **`main` push** | preflight + 仓库脚本测试 + npm 依赖审计 + 10 个 Java 测试分片（[`plan-java-shards.mjs`](../../scripts/dev/ci/plan-java-shards.mjs)）+ 发行包门禁（`runtime/cache/ide-static` 缓存 + `package-distribution.sh --all-modules` + 合并覆盖率 + Fat JAR 启动烟测）+ Client Web 覆盖率、静态检查与构建 + 2 Playwright 分片 + Daemon CI（含 5 平台归档构建与烟测）+ 双节点容器验收 + Docker 发布 | `:main` 与 commit SHA 镜像、应用归档（保留 1 天）与 Daemon 发布归档（保留 30 天） |
| **PR → `main` / `dev`** | preflight + 仓库脚本测试 + npm 依赖审计 + Java 分片 + 发行包门禁 + Client Web 静态检查、生产与测试类型检查、构建、Vitest 覆盖率及 2 个 Playwright 分片（不推送镜像或发布物） | 验证通过状态 |
| **`dev` push** | 基础 preflight + npm 依赖审计 + 源码构建 `:dev` | `:dev` 与 commit SHA 镜像（push） |
| **手动 `validate_only=true`** | 执行与 `main` 相同的验证和归档任务，跳过镜像发布 | 验证报告、应用与 Daemon 归档 |

### 双节点任务为什么没有启动

```mermaid
---
title: 制品依赖
---
flowchart TD
  J["Java 分片"] --> V["合并覆盖率并上传应用包"]
  A["发行包启动验收"] --> V
  D["Daemon 归档"] --> N["五平台烟测及其余检查通过"]
  V --> E["双节点制品验收"]
  N --> E
  E -->|仅主分支发布| P["与其他必需任务一起放行镜像"]
```

`distributed_e2e` 只在 `main` 或手动完整验证中等待 `validate` 与 `daemon_ci` 成功。它下载本次运行、同一提交的应用包和 Daemon 归档，核对版本、提交和摘要后运行免费双节点矩阵。失败、取消或跳过均阻止 `main` 发布。PR 与常规 `dev` 推送不启动该栈。任务条件由[工作流回归测试](../../scripts/dev/verify/repository/tests/workflow-validation-gates.test.mjs)核对。

### 其他任务与报告

`main` 首批并行启动基础检查、Java 分片、发行包验证、前端覆盖率和 Daemon CI。基础检查通过后，仓库脚本测试、npm 依赖审计、前端静态检查与构建和浏览器测试可同时执行。Java 分片按 CI 实测类耗时分配，全部成功后才合并覆盖率。`main` 发布只使用同一次运行、同一提交的已验证 JAR，`dev` 从源码构建；两者均发布 `linux/amd64` 镜像。

Daemon CI 先构建发行归档，每个平台再用同一台 runner 依次完成源码测试和归档烟测。`native-coverage` 在平台测试成功后按代码块取最大计数合并 Go `internal/native` 覆盖率，只打印比例，没有百分比下限；Windows 指定用例必须实际通过。Windows 归档烟测还会取出包内的 `rg.exe`，执行 `TestGrepMatchesRipgrep` 对照搜索路径与行号。跳过或没找到该测试都算失败。

[Daemon CI](../../.github/workflows/daemon-ci.yml) 还会在非 `main` 分支推送或 PR 命中指定路径时独立触发。独立触发时跳过归档暂存和实包烟测，仍跑平台源码测试。`quality` 还交叉构建 Windows arm64，但它不是第六个原生发行平台。非 `main` 分支推送时，`quality` 中的仓库脚本测试只运行 `globs` 指定的子集，其中检查各 Action 是否固定到完整提交 SHA 并运行工作流验证测试。

本地验证脚本的报告写入被 gitignore 的 `reports/`（含 `reports/e2e/`、`reports/reliability/`、`reports/performance/`、`reports/supply-chain/` 与离线文档 `reports/docs/`）。

## 参考文档

- [脚本入口索引](../../scripts/README.md)：仓库内开发、验证、发布与运维脚本的入口索引

---

上级：[开发者手册](README.md) · [系统设计](../system-design.md)
