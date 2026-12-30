# 离线工作区隔离测试栈

[compose.yaml](compose.yaml) 与 [scripts/dev/verify/smoke/offline-workspace.sh](../../scripts/dev/verify/smoke/offline-workspace.sh) 提供不依赖真实模型服务的容器测试环境：PostgreSQL、
MinIO 与 bucket 初始化、一个可配置 HTTP mock，以及可选的当前 App 镜像。它用于验证 Blob 存储和离线会话。

这个文件同时也是可靠性栈唯一的 Compose 定义，`offline-test` / `app` profile 服务于本页的离线
smoke，`reliability` profile 由
[scripts/dev/verify/reliability/stack.sh](../../scripts/dev/verify/reliability/stack.sh) 启动。
需要本地可用界面时用 [deploy/local](../local/README.md)；可靠性栈、分布式双节点和生产部署见
[部署与运行](../../docs/operations/deployment.md)。

## 前置条件

- Docker Engine 与 Docker Compose v2。
- `--with-app` 还需要 Node（宿主侧 smoke 脚本）。
- 所有宿主端口只绑定 `127.0.0.1`，服务位于本 Compose project 的独立 bridge 网络，不会加入
  生产或其它本地栈的网络。
- Compose 中的账号都是固定、可丢弃的测试值，不要替换成生产凭据。默认流程不配置也不调用
  远端环境、真实模型或付费接口。

MinIO 镜像的平台限制与源码许可见
[开发栈 MinIO 依赖](../dependencies/minio/README.md)；ARM 宿主需要 amd64 模拟能力。

## Profiles 与 project

`compose.yaml` 用三个 profile 划分服务；文件顶部的 `name: kk-studio-offline-test` 只是默认
project 名：

| profile | 服务 | 用途 |
| --- | --- | --- |
| `offline-test` | `postgres`、`minio`、`minio-init`、`http-mock` | 基础测试服务 |
| `app` | 上述基础设施 + `app` | 基础栈加当前 App 镜像 |
| `reliability` | `reliability-postgres`、`reliability-minio`、`reliability-minio-init`、`reliability-app`、`daemon-ingress`、`workspace-init`、`daemon` | 与离线 smoke 完全隔离的可靠性栈 |

基础设施和 app 服务都带 profile，默认配置不会启用它们：手动命令必须显式写
`--profile offline-test`（只启动基础设施）或 `--profile app`（基础设施加 app）。

本页所有手动命令都显式指定 `kk-studio-offline-test` project。可靠性栈使用
`reliability-*` 服务名和独立的 `reliability` 网络，只通过 `stack.sh` 在
`kk-studio-reliability` project 中启动；因为这个 Compose 文件是共用的、默认 project 是
`kk-studio-offline-test`，手工执行可靠性 Compose 命令时必须始终同时给出
`-p kk-studio-reliability` 与 `COMPOSE_PROFILES=reliability`，覆盖可能继承的其他 profile；
否则会落进离线 smoke 的 project 或混入不属于可靠性栈的服务，
并可能被 `down --volumes` 连同 smoke 数据一起删除。可靠性栈的卷名前缀是
`kk-studio-reliability_*`，与本页的 `kk-studio-offline-test_*` 互不影响，两套清理命令不要混用。
启动前确认同一项目内没有其他容器占用数据库或存储卷。下方 `down --volumes` 会删除可靠性项目的数据，确认可丢弃后再执行。

```bash
./scripts/dev/verify/reliability/stack.sh up
./scripts/dev/verify/reliability/stack.sh status
./scripts/dev/verify/reliability/stack.sh down --volumes
```

## 一键验证

**只在隔离环境执行。** 脚本拒绝使用已有容器、网络或卷的项目，退出时删除本次创建的栈和卷。并行运行时给 `OFFLINE_TEST_PROJECT_NAME`、`OFFLINE_TEST_APP_IMAGE`、`BUILDKIT_CACHE_MOUNT_NS` 和四个 `OFFLINE_TEST_*_PORT` 分别指定未占用的值。

```bash
./scripts/dev/verify/smoke/offline-workspace.sh
./scripts/dev/verify/smoke/offline-workspace.sh --with-app
```

[scripts/dev/verify/smoke/offline-workspace.sh](../../scripts/dev/verify/smoke/offline-workspace.sh) 依次执行：

1. 以 `offline-test` 和 `app` profile 分别校验 Compose 配置；
2. 确认没有同名项目资源，从空数据启动；
3. 用显式 `docker build` 构建当前应用 Dockerfile（不委托 Compose 构建），更新本机同名镜像 tag；
4. 启动依赖并等待 healthcheck（基础设施按服务名显式启动，app 走 `--profile app`）；
5. 在应用 runtime image 中确认非 root `kkstudio` 用户以及 媒体处理使用的 `ffmpeg` / `ffprobe` / `kk-studio-heif-probe`；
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
检查失败即非零退出并输出诊断。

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
