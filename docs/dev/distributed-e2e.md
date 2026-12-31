# 端到端验收矩阵

如果请求在 A 成功，但连接在 B，怎样证明两端看到的是同一次操作？先按下表选择能复现这种分离的环境，再核对用户能看到的结果和实际副作用。HTTP 200、进程存活、数据库有记录，各自都不足以证明一次操作成功。跨节点请求要核对接收请求的节点、拥有连接的节点和操作对象；跨客户端操作要核对每个会话的可见结果及持久化后的唯一事实。

## 执行入口与范围

从仓库根目录执行。用独立工作目录、空数据库、测试账号与临时宿主目录，不接入实际部署。准备 Git、curl、JDK 21、Maven、Node 24、Go 1.27.4、Docker Compose v2、OpenSSL 和前端 Playwright 的 Chromium。先用 `npm --prefix client/web ci` 安装锁定依赖，再用 `npm --prefix client/web exec -- playwright install chromium` 安装浏览器。单实例另需 `lsof` 检查端口。双节点栈要求本机 Docker Unix socket；设置 `export JAVA_HOME="$JAVA_HOME_21"` 供 `keytool` 创建临时信任库。容器用例使用受控模型响应；不指定真实模型、真实分支或付费参数。

| 入口 | 实际边界 | 不证明什么 |
| --- | --- | --- |
| `scripts/dev/verify/e2e/run.sh --ui --with-tools --rebuild` | 单实例 API、浏览器、Daemon 和工具；先核对用例清单，再查 `reports/e2e/latest/report.md` | 节点切换、真实模型的判断 |
| `scripts/dev/verify/e2e/run.sh --distributed` | [双节点栈](../../deploy/distributed/compose.yaml)，共享 PostgreSQL 与 MinIO，独立 App、Daemon 与 TLS 入口。运行[分布式用例](../../scripts/dev/verify/e2e/cases/distributed.mjs)和适用的免费 API 用例 | 不运行整套单实例 UI；其中的 Chromium 传输验证不代替 Studio 页面操作 |
| [生产链脚本](../../scripts/dev/verify/production-interop.sh) | 打包 SPA、真实浏览器、临时 PostgreSQL 17、真实 Go 进程、校验摘要的受管 IDE。目录用例用两个 Jetty，分别验证共享库和独立库 | 多个浏览器上下文表示独立登录会话，不代表多台物理设备；Linux 运行结果不代表其他操作系统 |
| Web 模块定向集成测试 | 在下述用例指定的真实节点和数据库上控制并发时点，检查账本、历史、文件与回执。应用实例可以同 JVM | 关闭 Spring 上下文不等价于强杀容器；受控宿主或存储实现不等价于真实进程或对象存储 |

`--distributed` 必须单独执行，不能与 `--ui`、`--with-tools`、`--with-storage`、`--with-branch` 或真实模型参数组合。用 `--only <case_id>` 定位单个失败项，不能用它代替完整矩阵。两次运行之间先分别保存脱敏报告，避免 `latest` 覆盖前一次证据。

## 浏览器、账号与部署

| 入口与拓扑 | 操作顺序 | 必须观察到的结果 |
| --- | --- | --- |
| [目录协作](../../server/web/src/test/java/fun/fengwk/kkstudio/web/events/SpaceCollaborationAcceptanceTest.java)：共享库，所有者接 A，成员独立登录两次分别接 B、A | 比较实例 ID 和各自 `connected.eventNodeId`。成员在 B 编辑，所有者在 A 提交，成员按旧值提交，再选保留草稿并保存 | 首帧是完整快照，后续为当前订阅的增量；输入内容和焦点保留，旧值写入返回 `409 DIRECTORY_CHANGED`；确认后另外两端看到成员提交 |
| 同一目录，断开 B 上一个成员的 TCP 连接 | 先见旧连接关闭，再由 A 修改。另一成员会话保持在线。原地址改接 A 后继续改名 | 离线端未提前看到修改；在线端立即收到增量。恢复端不导航、不调用 HTTP `/tree`，新连接、新订阅的完整快照包含离线期变更，随后能继续收增量 |
| 同一登录会话，HTTP 写 A，事件订阅在 B | 同一页面换回 B，再从该浏览器上下文直接对 A 提交带原值的改名请求；请求不跟随重定向 | 返回 204。原 B 连接收到对应增量，全部三个页面一致。这里用浏览器上下文发 HTTP 请求，不模拟负载均衡器 |
| 成员分别接 A、B，所有者在 A 撤销成员资格 | 在成员对话框确认移除前，核对两端节点、连接仍打开且订阅未换。移除返回 `200`，确认框消失；撤权后所有者再改名 | 两条成员会话均移除目录并提示失权，读树返回 `404 RESOURCE_NOT_FOUND`。所有者收到增量。两端收到不带资源 ID 的列表变更提示后，检查所有连接（含已替换的连接）均未收到后续私有改名帧 |
| [定时任务编辑冲突](../../server/web/src/test/java/fun/fengwk/kkstudio/web/events/ScheduleConflictAcceptanceTest.java)：同账号独立登录 A、B | A 创建禁用的定时任务。B 在页面中编辑标题，A 通过 HTTP 先改名，B 再按旧版本保存 | B 收到 `409 version_conflict` 并提示冲突，保留草稿并刷新列表。取消后重新编辑看到 A 的标题，A 回读版本只增加一次，定时任务仍禁用 |
| [部署隔离](../../server/web/src/test/java/fun/fengwk/kkstudio/web/events/SpaceDeploymentIsolationAcceptanceTest.java)：两套数据库、不同部署 ID、相同用户号和空间号 | 同一 Chromium 上下文、同一源，A → B → A → B。每次关闭页面并断开旧连接、清除登录 Cookie，保留站点存储，使用目标部署新登录。通过键盘向不同方向调整侧栏 | 每次核对 `/api/auth/deployment` 与 `/api/auth/me`。B 首次不继承 A 的宽度，两次返回均还原各自保存的宽度。不同域名、预写期望缓存或复用另一部署的登录令牌均不构成证据 |

**用户工作台**：目录增量不证明跨空间标签页同步。用 [WorkbenchTabsPostgresTest](../../server/studio/src/test/java/fun/fengwk/kkstudio/studio/workbench/WorkbenchTabsPostgresTest.java) 核对用户隔离、重排与版本更新的原子性，以及同版本并发修改只有一次提交、一次通知。跨端另验同一账号重读后布局和窗格绑定一致，选中、焦点、滚动、草稿和 IDE 视图租约不随布局复制。

**同一宿主的双部署卡片**：[Daemon 卡片隔离](../../server/web/src/test/java/fun/fengwk/kkstudio/web/events/DaemonCardDeploymentIsolationIntegrationTest.java)使用同一个临时用户目录和卡片根目录。两个部署各自签发绑定码，真实 `kk-cli daemon bind` 通过标准输入兑换。两张卡片同名同号，裸名、裸号必须报告歧义，完整选择器分别通过检查。先启动 B，只有 B 可用；再启动 A，两端同时 READY 且实例 ID 不同。停 A 后，B 必须在原代次成功探测新建目录，不能只检查缓存的 READY 状态。

## 同键并发、准备与执行授权

[跨节点宿主准备](../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/cluster/EnvironmentHostPreparationCrossNodeIntegrationTest.java)使用两套 Web 实例、共享库和真实 Daemon。定向执行：

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -pl web -am test \
  -Dtest=EnvironmentHostPreparationCrossNodeIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

- **同键发消息**：同一账号两次登录，两个客户端分别请求 A、B。持住同一执行根的锁，确认两个请求都在等待后再放行。模拟首个调用者未取得回执，换节点重放。回执的 Session、Thread、Control 与序号相同，只有一条命令、一个执行授权、一次受控模型执行和一组历史。换正文或换另一位有权限的成员复用原键，返回 `409 IDEMPOTENCY_KEY_REUSED`，不返回原控制号和序号。
- **已准备、未接纳**：宿主真实创建 Git 工作区后丢弃回执，关闭准备节点，等待原认领失效。同键从另一节点接续，只能检查原代次的原目标，不能重复创建、另发写命令或移动目录。核对同一提交、同一工作树、一个会话放置。定时任务的认领、发生时间和版本另由 `SchedulesPostgresIntegrationTest` 验证，不能从手动创建的成功推断。
- **不同协议，同一业务**：[真实 CLI 进程](../../server/web/src/test/java/fun/fengwk/kkstudio/web/EnvironmentExecProcessIntegrationTest.java)通过执行 IPC 调用 Web 使用的目录、分支、定时任务和工作区服务。核对终端结果、Web 回读和实际文件。自批必须拒绝，允许的用户审批后才产生写入。目录与定时任务写入在执行失权时回滚；同一操作不能同时报告拒绝和留下新业务数据。事务回滚、历史读取权限和只读快照分别查 `DirectoryOperationsTest`、`SchedulesPostgresIntegrationTest`、`ExecutionThreadQueryPostgresTest` 和 `HarnessRequestSummaryAuthorizationTest`。
- **CLI 本人确认**：要求本人确认的命令即便在 YOLO 下也须停在待确认状态。用 [CliConfirmationsPostgresTest](../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/account/CliConfirmationsPostgresTest.java) 核对非发起人不能确认、请求被替换或过期后不可用、消费与写入同事务回滚和成功后不可重用。数据库测试不能代替登录 Web 确认、向原执行转交确认码并回读业务结果的验证。
- **两位用户操作同一空间**：两个真实 CLI 分别以所属用户的执行身份、用同一请求键创建会话，各自重放只返回自己的原结果。同一用户改参重放必须被拒绝。双方轮流改名，另一端按旧标题提交得到 `DIRECTORY_CHANGED`；两端通过 Web 回读创建者、会话数、分支和新标题。
- **撤权与恢复的先后**：[成员与资产撤权测试](../../server/web/src/test/java/fun/fengwk/kkstudio/web/SpaceMemberRevocationTurnPostgresIntegrationTest.java)分别控制命令接纳先于撤权和撤权先于接纳。撤销环境直授时检查在途回合停止；若处理延迟通知时资格已恢复，原回合与恢复后接纳的回合均不应被误停。
- **压缩后的撤权**：[自动压缩测试](../../server/web/src/test/java/fun/fengwk/kkstudio/web/runtime/AutomaticCompactionPostgresIntegrationTest.java)在溢出压缩完成、续写已认领但未执行时移除成员。提交后监听器必须停止该成员的待续写回合，记录 `ACCESS_REVOKED`；旧任务返回 `LOST_OWNERSHIP`，受控模型调用次数不增加。移除无关成员不影响续写，已结束的线程保持原状态。

## 容器故障与恢复

### 本地定位失败项

双节点指两台应用，不是两台 Daemon。[启动脚本](../../scripts/dev/verify/e2e/distributed.sh)先等两个应用健康，再初始化独立工作区、经 TLS 入口绑定三张卡片。箭头表示启动时在哪个应用上检查就绪状态。

```mermaid
---
title: 就绪检查
---
flowchart TD
  A["Daemon A"] --> X["应用 A"]
  C["Daemon C"] --> X
  B["Daemon B"] --> Y["应用 B"]
  X --> R["三个环境均就绪后运行用例"]
  Y --> R
```

C 参与目标切换、节点接管和进程恢复测试。判断实际归属仍须读当前租约。

```bash
# 定位数据库断连；复验整个双节点矩阵时去掉 --only 和 ID
./scripts/dev/verify/e2e/run.sh --distributed --only distributed.db_loss_fail_closed
```

本地只在工作树干净且两个镜像的提交标签都匹配 HEAD 时复用镜像，否则重新构建。`--rebuild` 控制单实例 JAR，不控制这里的镜像。默认矩阵还运行适用的免费 API 用例，排除依赖宿主回环模拟服务的 `host-mock` 用例和前端代理用例。仅筛 `--level L5` 会漏掉其他级别。

### 复验同一批发行制品

本地复验制品时，把 `RUNNER_TEMP` 指向当前用户独占、路径短且 Docker 可直接挂载的真实临时目录。过长的路径会使 Chromium 无法创建 Unix socket；`/proc/<pid>/cwd` 一类进程路径不能用作容器的 TLS 挂载路径。

在 Linux amd64 上准备同一运行下载并解包的应用目录和 Daemon 的 `linux-amd64` 子目录。用 [CI 制品验收脚本](../../scripts/dev/ci/distributed-e2e.sh)复验：

```bash
env JAVA_HOME="$JAVA_HOME_21" bash scripts/dev/ci/distributed-e2e.sh \
  "$RUNNER_TEMP/verified-app" "$RUNNER_TEMP/daemon-release/linux-amd64"
```

1. 拒绝不干净的工作树或与 HEAD 不符的 `GITHUB_SHA`。核对版本、提交、应用清单、Daemon 归档及摘要、元数据和可执行文件。
2. 用 Buildx 将已验证制品装入本轮独占的镜像，设置 `DISTRIBUTED_REQUIRE_PREBUILT=1`。此时再遇工作树改动、镜像缺失或提交标签不符，`run.sh` 返回 3，不回退到源码构建。
3. 按[默认选择规则](../../scripts/dev/verify/e2e/run-matrix.mjs)核对 `latest/summary.json`。至少选入 10 个要求 `distributed` 的用例；所有选入项都必须恰好通过一次，额外、重复、缺失、失败或跳过均不通过。执行和清理也必须成功。脚本退出时删除本轮临时目录（含报告）和自建镜像，定位失败看输出的计数与用例 ID。异常分支见[制品验收测试](../../scripts/dev/verify/e2e/tests/distributed-artifacts.test.mjs)。

### 故障与业务断言

以下用例 ID 均带 `distributed.` 前缀。A、B 表示不同应用实例，Daemon 的连接归属以数据库当前 READY 租约为准，不能从容器名推断。故障注入只作用于本次测试栈。

| 用例 | 注入时点与动作 | 判定依据 |
| --- | --- | --- |
| `shared_state` | A 创建环境，B 签发绑定码，A 替换；以旧版本和当前版本分别更新，最后跨节点删除 | 签发不推进版本，旧版本 409，非法字段 400 且不落库；合法更新在对端可读，删除后两端 404 |
| `lease_routing` | 两台 Daemon 各连一个 App，分别经两个 App 读取两台环境 | 两端 READY，身份、版本、宿主事实和能力一致，不能遗漏非本机连接 |
| `db_loss_fail_closed` | 只切断 A 到数据库的网络，保留其 Daemon 连接；随后恢复网络 | 依赖数据库的读取必须失败，不能用本机连接冒充权威结果。恢复后两端在限定时间内回到 READY，宿主事实不变 |
| `host_preparation_non_owner` | 验明租约属 A，从 B 创建空会话，再从 B 提交回合 | 两端读到同一分支 `IDLE` 与 `TURN_END`，原租约代次不变 |
| `z0_browser_daemon_rtc` | Chromium 经应用 A 向 Daemon B 上传：直连、协商失败后中继、受理后断开事件路由 | 分别核对传输路径、一次签发与唯一结果或失败、实际 Temp 文件和数字回执；受理后断开不能重传 |
| `z0_browser_target_change` | 已签发但尚未打开 FILE 时，Daemon C 接替 Daemon B | 旧请求 `TARGET_CHANGED`，无 FILE 和 Temp 回执。新操作号重新签发，目标为新实例，上传成功 |
| `z0_cli_env_exec_cp` | 跨两个 READY 环境执行真实命令与复制 | 命令只执行一次，复制 `COMPLETE`，目标字节相同且源保留；不从 CLI 成功反推传输路径 |
| `graceful_drain_handover` | 工具进入 `RUNNING` 后向持有节点发 `SIGTERM` | 对端挂接并交付 `SUCCEEDED`，`attempt=1`，无 `UNKNOWN`，未确认执行最终为空 |
| `crash_failover` | 相同阶段向持有节点发 `SIGKILL` | 租约到期后对端接管并成功，原节点未确认的 TOOL 退出事实不能被伪造为已确认 |
| `daemon_restart_unknown` | REMOTE 代次未确认时强杀并重启 Daemon，保留日志而进程不可恢复 | `RECOVER_NOT_FOUND` 后工具为 `UNKNOWN`，REMOTE 仍为 `UNCONFIRMED`，分支为 `EXIT_PENDING`；不能另起进程重做。删除分支返回 `409 EXECUTION_NOT_SETTLED`，回读仍有同一退出记录，随本次临时栈销毁 |

## 编辑、文件与平台边界

- **异常视图恢复**：[IdeRecoveryControlChainTest](../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeRecoveryControlChainTest.java) 验证 Web 接口到 Daemon 的控制链。环境所有者列表中看不到他人的备份，直接读删返回 `409`；作者使用旧版本读删也返回 `409`。撤销环境直授后，作者列举、读取、删除均返回 `404`。恢复授权后核对分页、分段读取和显式删除；删除前备份仍在，删除后文件消失，再读返回 `409`。
- **工作台**：`IdeConnectionEndedCrossNodeIntegrationTest` 分离 HTTP 与事件连接所属节点，核对绑定、断线、回执丢失、恢复和旧代次拒绝。`IdeOwnerHandoffCrossNodeIntegrationTest` 核对连接归属移交。`IdeSharedDocumentsProductionChainAcceptanceTest` 的两个用户分别经 A、B 建立事件连接，开窗 HTTP、IDE 数据流和 Daemon 均在 A；核对实际绑定节点和连接后，两人在独立工作台编辑同一文件，撤销只影响本地改动；保存前原文件不变，保存保留 BOM；关闭并重启 Daemon 后从未保存入口取回草稿。`IdeLeaseExpiryAcceptanceTest` 必须实际经历租约到期，核对备份、原件和旧访问失效。
- **文件与撤权**：`LocalTurnProductionChainTest` 在 COPY 传输中撤权，核对远端退出回执、暂存清理和目标未发布。资源下载核对正式引用、下载字节、部署与环境限定的 Temp 路径；最后引用释放后旧链接不产生新文件或回执。对象存储为替身的测试只证明接口以上的行为；实际对象读写另查容器 Blob 用例。
- **发行**：按 [Daemon 工作流](../../.github/workflows/daemon-ci.yml) 在 Linux amd64/arm64、macOS amd64/arm64、Windows amd64 分别核对归档、启动及平台安装行为。跨编译和检查文件头不能代替原生运行。受管 IDE 使用同一源码提交的五份归档，校验摘要及[静态资产一致性](../../scripts/dev/lib/stage-ide-static.mjs)，禁止用旧版本的冒烟结果代替新制品。

## 通过条件

记录源码提交、运行入口、所选拓扑、实际节点与会话数量、替身边界、选入、通过、失败、跳过和未执行项。每项都要能追到用例和业务断言。依赖缺失、应用启动失败、未取得 runner、条件开关未启用均不能算通过。仅在发生条件满足后注入故障，使用有界业务条件等待，不用固定延时或重复写入掩盖失败。

结束时恢复故障网络，关闭浏览器、进程和临时应用，确认本次项目容器、网络、数据卷和临时 TLS 材料已释放。不得删除其他项目的资源。报告不记录登录凭据、绑定码、授权链接或模型密钥。发版前逐项核对受影响的矩阵行、架构检查、对应平台运行结果和同一候选制品；任何必需项失败、跳过或缺少结果都不能判为验收完成。

---

上级：[开发者手册](README.md) · [系统设计](../system-design.md)
