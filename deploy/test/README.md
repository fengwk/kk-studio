# 离线工作区隔离测试栈

要验证对象存储或应用接口，用[一键验证](#一键验证)：真实 PostgreSQL 和 MinIO 配合可控 HTTP 模拟服务，不调用付费模型。要检查绑定和工具运行环境，用[可靠性栈](#可靠性栈预检)：它会启动真实 Daemon，付费评测另行启用。两条路径共用 [compose.yaml](compose.yaml)，但必须分开管理数据。
需要本地可用界面时用 [deploy/local](../local/README.md)；其他部署方式见
[部署与运行](../../docs/operations/deployment.md)。

## 前置条件

- Docker Engine 与 Docker Compose v2。
- `--with-app` 还需要在宿主机安装 Node 24（用于运行 smoke 脚本，与容器内模拟服务的运行环境无关）。
- 所有宿主端口只绑定 `127.0.0.1`，服务位于本 Compose project 的独立 bridge 网络，不会加入
  生产或其它本地栈的网络。
- Compose 中的账号都是固定、可丢弃的测试值，不要替换成生产凭据。默认流程不配置也不调用
  远端环境、真实模型或付费接口。

MinIO 镜像的平台限制与源码许可见
[开发栈 MinIO 依赖](../dependencies/minio/README.md)；ARM 宿主需要 amd64 模拟能力。

## Profiles 与 project

profile 决定启用哪些服务，project 决定容器、网络和卷归哪个项目。只换 profile 并不会改掉默认项目名 `kk-studio-offline-test`。

| profile | 服务 | 用途 |
| --- | --- | --- |
| `offline-test` | `postgres`、`minio`、`minio-init`、`http-mock` | 基础测试服务 |
| `app` | 上述基础设施 + `app` | 基础栈加当前 App 镜像 |
| `reliability` | `reliability-postgres`、`reliability-minio`、`reliability-minio-init`、`reliability-app`、`daemon-ingress`、`workspace-init`、`daemon` | 与离线 smoke 完全隔离的可靠性栈 |

基础设施和 app 服务都带 profile，手动启动时显式设置 `COMPOSE_PROFILES=offline-test` 或 `COMPOSE_PROFILES=app`。

手动离线命令显式指定 `-p kk-studio-offline-test`。可靠性栈用 `stack.sh` 管理独立网络，默认指定 `-p kk-studio-reliability` 和 `COMPOSE_PROFILES=reliability`。手动检查 Compose 时也要同时指定项目与 profile，覆盖继承的配置。**不要混用清理命令**：`down --volumes` 会删除指定项目的卷，先核对前缀是 `kk-studio-reliability_` 还是 `kk-studio-offline-test_`。

## 一键验证

**只在隔离环境执行。** 脚本拒绝使用已有容器、网络或卷的项目，退出时删除本次创建的栈和卷。并行运行时给 `OFFLINE_TEST_PROJECT_NAME`、`OFFLINE_TEST_APP_IMAGE`、`BUILDKIT_CACHE_MOUNT_NS` 和四个 `OFFLINE_TEST_*_PORT` 分别指定未占用的值。

```bash
./scripts/dev/verify/smoke/offline-workspace.sh
./scripts/dev/verify/smoke/offline-workspace.sh --with-app
```

[scripts/dev/verify/smoke/offline-workspace.sh](../../scripts/dev/verify/smoke/offline-workspace.sh) 依次执行：

1. 检查 Docker 及项目是否为空，启用应用时还检查 Node；
2. 校验基础配置和启用 `app` 的 Compose 配置；
3. 用显式 `docker build` 构建当前应用 Dockerfile（不委托 Compose 构建），更新本机同名镜像 tag；
4. 再次检查项目为空，注册退出清理，启动依赖并等待 healthcheck（基础设施按服务名显式启动，app 走 `--profile app`）；
5. 在应用 runtime image 中确认非 root `kkstudio` 用户以及媒体处理使用的 `ffmpeg` / `ffprobe` / `kk-studio-heif-probe`；
6. 执行 PostgreSQL `SELECT 1`，检查 MinIO bucket 与 HTTP mock（health、确定性 OpenAI SSE）；
7. 无论成功或失败，都执行 `down --volumes --remove-orphans`，失败时先输出 compose 诊断。

默认应用镜像 tag 为 `kk-studio-app:offline-test`；同名旧镜像 tag 会被本次构建更新。
脚本接受 `--with-app`、`--with-session` 与 `-h` / `--help`；`--with-session` 同时启用应用，并额外运行会话检查；其它参数报错退出。离线栈不启动 Daemon，检查会选取当前账号可见的第一个 `READY` 环境，以 `/workspace` 为工作目录；没有就绪环境会失败，不会跳过。

`--with-app` 在步骤 6 之后用仓库内极小 PNG fixture（[`server/platform/runtime/src/test/resources/fun/fengwk/kkstudio/platform/storage/media/tiny.png`](../../server/platform/runtime/src/test/resources/fun/fengwk/kkstudio/platform/storage/media/tiny.png)）检查应用契约：

- 全局 Blob `reserve -> checksummed create-only PUT -> complete`，验证首次写入成功、不同内容的
  重复写入被 MinIO 拒绝、original 字节不变、URL DTO 不暴露 bucket/key；
- 配置 OpenCLI 并检查连接。Studio API 入口只接受隔离栈的 `http://127.0.0.1:<端口>`。检查期间将后端私网目标限定为模拟服务 `opencli-hub`，带 `--with-session` 时再加 `stub.local`。结束时按本次写入的版本恢复原设置，版本冲突则报错，不覆盖并发修改。HTTP mock 仅在指定 `--opencli-bearer-token` 时提供只读 `GET /api/resources/dates`，缺少或使用错误的 Bearer 密钥时返回 401；
- 确认部署号为 UUID、用户号和空间号为正十进制字符串，新空间的目录恰好是 `{groups: [], sessions: []}`；
- `--with-session` 的离线 Chat smoke 通过 `POST /api/chat-spaces/{spaceId}/sessions` 创建会话并提交首条消息，再轮询对应 Thread 至 quiescent；断言持久化的 assistant MESSAGE、`TURN_END` 为 `COMPLETED`，且没有 `ASSISTANT_ERROR`。

这条 smoke 使用容器内 mock，不需要浏览器登录或真实 Provider 凭据，也不提交付费请求。
检查失败即非零退出并输出诊断；成功时看到 `All isolated container checks passed`。

## 可靠性栈预检

从仓库根目录运行 [stack.sh](../../scripts/dev/verify/reliability/stack.sh)。需要本机 Docker Unix socket、空项目、curl、Node、OpenSSL 和 JDK 21 的 `keytool`。默认应用、MinIO 和 TLS 入口端口分别为 `18091`、`19002`、`18443`。保持同一用户、`TMPDIR` 和项目名，确保后续命令能找到本轮 TLS 文件。

```bash
export JAVA_HOME="$JAVA_HOME_21"
./scripts/dev/verify/reliability/stack.sh up
./scripts/dev/verify/reliability/stack.sh status
./scripts/dev/verify/reliability/stack.sh inspect
```

`up` 默认构建镜像，经临时 TLS 入口绑定并等待 `docker-reliability` 就绪，不同步模型凭据。`status` 只展示状态；`inspect` 还检查非 root 用户、工作区命名卷和只读证书挂载、可写 `/workspace`、发行包自带的 Node、npm、Git、Bash、CLI 与 code-server 入口，要求找不到 `rg`、`fd` 和 Java。卡片检查及认证后的环境查询都通过才显示 `isolation inspection passed`。

**仅在获准调用付费模型时**：在启动前安全注入 `TEST_MINIMAX_BASE_URL` 和 `TEST_MINIMAX_API_KEY`，用 `up --sync-minimax` **代替**上面的 `up`。两项都空不会同步，只给一项会失败。完成预检后：

1. 让 `PI_ANCHOR`、`PI_BASE_ANCHOR` 分别指向获准使用且干净的 pi、pi-base Git 工作树。运行 `./scripts/dev/verify/reliability/stack.sh snapshot`，把去掉远端的快照复制进工作区卷。
2. 按[付费评测条件](../../docs/dev/testing-and-ci.md#先分清可靠性回归和付费评测)检查预算和用例，再运行 `node scripts/dev/verify/reliability/run-agent-matrix.mjs --only <case-id> --max-cost-usd <金额>`。每例从快照重建可写副本；修复用例还会在可联网的临时容器中执行 `npm ci`。

两条路径结束时都要清理。`down` 保留卷，下一次 `up` 要求空项目；确认本轮数据可丢弃后用 `./scripts/dev/verify/reliability/stack.sh down --volumes` 删除。

## 手动使用

以下命令均在仓库根目录执行。

```bash
# 仅启动常驻依赖，再单独运行一次性 bucket 初始化
COMPOSE_PROFILES=offline-test docker compose -p kk-studio-offline-test -f deploy/test/compose.yaml up -d --wait postgres minio http-mock
COMPOSE_PROFILES=offline-test docker compose -p kk-studio-offline-test -f deploy/test/compose.yaml run --rm --no-deps minio-init

# 启动依赖和应用
COMPOSE_PROFILES=app docker compose -p kk-studio-offline-test -f deploy/test/compose.yaml up -d --build --wait

# 停止容器和网络，保留手动验证的数据
COMPOSE_PROFILES=app docker compose -p kk-studio-offline-test -f deploy/test/compose.yaml down --remove-orphans

# 确认测试数据可丢弃后才执行：删除数据库、对象存储及退出确认卷，无确认提示
COMPOSE_PROFILES=app docker compose -p kk-studio-offline-test -f deploy/test/compose.yaml down -v --remove-orphans
```

每条命令都要显式给出 profile：`COMPOSE_PROFILES=offline-test` 只启用基础测试服务，
`COMPOSE_PROFILES=app` 同时启用基础设施和 app。不要在这些命令里启用 `reliability`，可靠性栈
始终通过 `stack.sh` 在 `kk-studio-reliability` project 中运行（见上节）。

没有 app 时，不要对全部服务直接 `up --wait`：成功退出的 `minio-init` 没有常驻 health 状态，
此时也没有 app 的 `service_completed_successfully` 依赖承接它。上面的两步与 smoke 脚本一致。
启动 app 时它会等待 `minio-init` 成功退出。手动启动默认保留已有数据；需要构建时 Compose 使用
[deploy/local/Dockerfile](../local/Dockerfile)，也可先自行构建镜像。

默认宿主地址：

| 服务 | 地址 |
| --- | --- |
| PostgreSQL | `127.0.0.1:15432` |
| MinIO S3 API | `http://127.0.0.1:19000` |
| HTTP mock | `http://127.0.0.1:18089` |
| 可选 app | `http://127.0.0.1:18088` |

宿主端口可分别用 `OFFLINE_TEST_PG_PORT`、`OFFLINE_TEST_MINIO_PORT`、`OFFLINE_TEST_MOCK_PORT`、
`OFFLINE_TEST_APP_PORT` 覆盖，应用镜像 tag 用 `OFFLINE_TEST_APP_IMAGE` 覆盖；容器内端口固定。
`KK_STUDIO_STORAGE_S3_*` 指向容器内 `minio:9000`，public endpoint 指向
`http://127.0.0.1:19000`，媒体进程使用容器内 `ffprobe`/`ffmpeg`/`kk-studio-heif-probe`，临时目录 `/tmp`。
离线栈使用 `minio-data`、`postgres-data` 和应用独占的 `execution-exits` 卷，默认 Docker 卷名以 `kk-studio-offline-test_` 开头。

本栈不预置 Catalog。离线对话 smoke 通过 Catalog API 创建 `stub` Provider
（`base_url` 为 `http://stub.local:8080/v1`）、`acceptance-stub` Model 和指向它的
`default-assistant` Agent；本栈把 `stub.local` 配成 HTTP mock 的网络别名，由其内置的
`POST /v1/chat/completions` 确定性 SSE 应答。

## 构建代理

应用镜像构建使用 BuildKit Maven/npm cache。脚本继承标准 `HTTP_PROXY` / `HTTPS_PROXY` /
`NO_PROXY`（含小写形式）；能解析为 Java proxy 参数的 HTTP(S) 代理会让脚本默认选择 host build network，
不只限于 loopback。Maven proxy 参数同时显式生成；代理值不会进入 runtime 镜像。

可用 `OFFLINE_TEST_BUILD_HTTP_PROXY`、`OFFLINE_TEST_BUILD_HTTPS_PROXY`、
`OFFLINE_TEST_BUILD_NO_PROXY`、`OFFLINE_TEST_BUILD_NETWORK` 和 `OFFLINE_TEST_BUILD_MAVEN_OPTS`
覆盖；带认证或非标准 URL 的代理应显式提供后两项。脚本不委托 Compose 构建镜像，因为部分
Docker Compose/BuildKit 组合会静默忽略 `build.network=host`。

## 注入 mock routes

HTTP mock 固定提供 `/health` 和内置 `POST /v1/chat/completions` SSE stub。自定义 route 从 JSON 文件读取（每个请求重新读取），
在内置 chat completions stub 之前匹配：按 HTTP method 与 URL path 精确匹配，可选的字符串
`bodyIncludes` 要求 UTF-8 请求体包含该子串；多条 route 同时满足时取文件中的第一条。没有 route 命中时
才交给内置 stub。默认 [mock/routes.json](mock/routes.json) 为空。

```bash
OFFLINE_TEST_MOCK_ROUTES=/absolute/path/to/routes.json COMPOSE_PROFILES=offline-test \
  docker compose -p kk-studio-offline-test -f deploy/test/compose.yaml up -d --wait postgres minio http-mock
```

route 文件格式：

```json
{
  "routes": [
    {
      "method": "GET",
      "path": "/example",
      "status": 200,
      "headers": {
        "X-Test-Route": "example"
      },
      "json": {
        "result": "fixture"
      }
    },
    {
      "method": "POST",
      "path": "/v1/chat/completions",
      "bodyIncludes": "\"role\":\"tool\"",
      "status": 200,
      "headers": {
        "Content-Type": "text/event-stream"
      },
      "body": "data: {\"id\":\"mock-cmpl\",\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"
    }
  ]
}
```

响应可以使用 `json`，或使用字符串 `body` 并自行设置 `Content-Type`。
