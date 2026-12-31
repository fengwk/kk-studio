# 本地栈：App、PostgreSQL 与 MinIO

想在自己的电脑上试用 Studio，用 [Docker Compose](compose.yaml) 启动本地栈即可打开登录页。默认配置带公开测试账号，只能在隔离的开发环境中使用。

要发出第一条消息，还需要 Agent 和已就绪的执行环境。可以让 Studio 在环境中自动创建托管目录，也可以使用已有目录。没有共享环境时，另在目标机器上安装[守护进程（Daemon）](../../docs/operations/environment-daemon.md)。它以启动账号的权限操作真实文件，工作目录不是沙箱。

准备在本机安装 Daemon 时，先核对[目标平台和对应版本的发行包](../../docs/operations/environment-daemon.md#前置条件与平台)。Compose 从源码构建应用，不会构建或发布安装命令所需的 Daemon。

隔离测试栈、双节点部署和反向代理见[部署与运行](../../docs/operations/deployment.md)。

## 前置条件

- 准备好[仓库源码](../../README.md#快速开始)。在本机终端运行 `docker version`，应能看到客户端和服务端版本；`docker compose version` 应显示支持 `up --wait` 的 Compose v2 版本。
- 首次构建需要 BuildKit 和网络访问：拉取镜像、下载 Maven 与 npm 依赖、Ubuntu 软件包和 code-server 归档。宿主机不需要 JDK、Maven 或 npm。
- 默认宿主端口 `8080`、`8081`、`5432`、`9000` 未被占用。

MinIO 镜像的平台限制与源码许可见
[开发栈 MinIO 依赖](../dependencies/minio/README.md)；ARM 宿主需要 amd64 模拟能力。

## 启动并验证

**先确认本机没有要保留的同名项目。** 默认项目名固定为 `kk-studio-local`，换源码目录或宿主端口不会隔离已有容器和卷。已有数据时先看[更新与数据保护](#更新与数据保护)。

以下命令均在仓库根目录执行，宿主侧示例使用默认地址和端口；改过映射时同步调整浏览器地址、`curl` 和监听检查。

```bash
docker compose -f deploy/local/compose.yaml up -d --build --wait
```

`--wait` 在等什么？箭头表示启动依赖。若启动失败，沿图找到第一个未达到预期状态的服务。

```mermaid
---
title: 启动依赖
---
flowchart TD
  M[MinIO 健康] --> I[创建私有存储桶]
  I -->|成功退出| A[启动 app]
  M --> A
  P[PostgreSQL 健康] --> A
  A --> H[应用健康检查通过]
```

检查容器和宿主端口。`ps -a` 应显示 `postgres`、`minio` 和 `app` 为 `healthy`，一次性的 `minio-init` 为 `Exited (0)`。没有安装 `curl` 时也可用浏览器打开健康检查地址，确认 `status` 为 `UP`。

```bash
docker compose -f deploy/local/compose.yaml ps -a
curl -fsS http://127.0.0.1:8080/actuator/health
```

浏览器访问 <http://127.0.0.1:8080/>。默认新库的用户名和密码均为 `kkstudio`。

默认 `dev` 的测试管理员由 SQL 直接写入，没有预建空间。首次登录看到「No spaces assigned」（尚未分配空间）是正常的。点侧栏「New space」（新建空间），在「Name」填写名称，点「Save」。确认侧栏显示该空间后，按[完成第一次对话](../../README.md#完成第一次对话)准备 Agent 和环境。

状态异常时，先看对应服务的日志，再对照[常见问题](#常见问题)。下面第二条命令持续跟踪应用日志，按 `Ctrl+C` 只退出跟踪，不停止服务。

```bash
docker compose -f deploy/local/compose.yaml logs --tail=100 postgres minio minio-init app
docker compose -f deploy/local/compose.yaml logs -f app
```

### 构建失败时核对输入

[Dockerfile](Dockerfile) 分阶段构建 [Web 前端](../../client/web/package.json)、共享 IDE 静态资源和 Java 模块，最后在 JDK 21 构建容器中执行：

```bash
mvn -f server/pom.xml -Pdistribution -pl web -am -DskipTests -B -ntp \
  -Dkk-studio.frontend.dist=/build/frontend-dist \
  -Dkk-studio.ide.static=/build/ide-static package
```

这是镜像内部步骤，不用在宿主机重复执行。[打包配置](../../server/web/pom.xml)要求前端目录包含 `index.html` 且 IDE 静态目录存在，否则构建失败。两者分别进入 Spring Boot Fat JAR 的 `BOOT-INF/classes/static` 和 `BOOT-INF/classes/ide-static`。`app` 同时提供页面、前端路由回退和 API，无需单独启动前端。

## 地址与端口

本地 HTTP 下，主站和 IDE 地址必须同主机名、不同端口。默认从 `127.0.0.1:8080` 登录，再从会话打开 IDE；不要把主站换成 `localhost` 而让 IDE 仍用 `127.0.0.1`。

| 资源 | 地址 |
| --- | --- |
| Web UI | <http://127.0.0.1:8080/> |
| 独立 IDE Origin | <http://127.0.0.1:8081/>（映射到容器内 `8080`） |
| Catalog API | <http://127.0.0.1:8080/api/platform/providers> 等 |
| Health | <http://127.0.0.1:8080/actuator/health> |
| PostgreSQL | `jdbc:postgresql://127.0.0.1:5432/kk_studio`（用户 / 密码 `kk_studio`） |
| MinIO S3 API | <http://127.0.0.1:9000> |

容器内端口固定（`app` `8080`、PostgreSQL `5432`、MinIO `9000`），只有宿主绑定和映射可改。

## 配置

例如主站端口冲突时，在 Bash 中执行 `export KK_STUDIO_APP_PORT=18000`，在同一终端重新执行启动命令，然后用 `http://127.0.0.1:18000/` 和相应的健康检查地址验证。后续启动也要沿用相同设置。宿主端口改变后，`app` 仍经 Compose 网络连接 `postgres:5432` 与 `minio:9000`。

| 变量 | 默认 | 含义 |
| --- | --- | --- |
| `KK_STUDIO_APP_HOST` | `127.0.0.1` | 主站与 IDE 共用的宿主绑定地址 |
| `KK_STUDIO_APP_PORT` | `8080` | app 主站宿主端口（映射到容器内 `8080`；改它不会影响镜像 HEALTHCHECK） |
| `KK_STUDIO_IDE_PORT` | `8081` | 独立 IDE 宿主端口（同样映射到容器内 `8080`） |
| `KK_STUDIO_IDE_ORIGIN` | `http://127.0.0.1:8081` | 浏览器使用的 IDE Origin；未显式设置时端口跟随 `KK_STUDIO_IDE_PORT`，主机固定为 `127.0.0.1` |
| `KK_STUDIO_PG_HOST` / `KK_STUDIO_PG_PORT` | `127.0.0.1` / `5432` | PostgreSQL 宿主绑定地址与端口 |
| `KK_STUDIO_PG_DATABASE` / `KK_STUDIO_PG_USER` / `KK_STUDIO_PG_PASSWORD` | `kk_studio` | 初始数据库名、用户名与密码；disposable 本地值 |
| `KK_STUDIO_S3_HOST` / `KK_STUDIO_S3_PORT` | `127.0.0.1` / `9000` | MinIO 宿主绑定地址与端口 |
| `KK_STUDIO_S3_PUBLIC_HOST` | `127.0.0.1` | 预签名 URL 发布给浏览器的主机名或 IP |
| `KK_STUDIO_S3_BUCKET` | `kk-studio` | 初始 bucket |
| `KK_STUDIO_S3_ACCESS_KEY` / `KK_STUDIO_S3_SECRET_KEY` | `kk-studio` | MinIO 凭据；disposable 本地值 |
| `KK_STUDIO_S3_REGION` | `us-east-1` | S3 region |
| `KK_STUDIO_SPRING_PROFILES_ACTIVE` | `dev` | 传给 `SPRING_PROFILES_ACTIVE` |

[compose.yaml](compose.yaml) 还接受后台任务分发和本机并发上限等进程级参数，本地启动通常不需要覆盖。子代理并发上限由[系统设置](../../docs/server/platform/l2-identity-settings.md)的 `aiRuntime.subagent*` 管理，不通过环境变量配置。

把宿主绑定改成 `0.0.0.0` 等非 loopback 地址时，必须同时覆盖上面所有 PostgreSQL 与 MinIO
凭据，并把 `KK_STUDIO_S3_PUBLIC_HOST` 设为浏览器实际可访问的主机名或 IP：预签名 URL 不会
使用不可路由的绑定地址。`dev` 会加载公开测试账号，只能用于隔离的开发环境；面向局域网或公网部署时，请使用 `prod`、独立的新库和 TLS。本地 Compose 不传入首次管理员密码，仅切换 profile 不能完成生产初始化，见[部署与运行](../../docs/operations/deployment.md)。

## 数据与 Flyway

PostgreSQL 保存业务数据，MinIO 保存附件和媒体对象。默认 `dev` 配置下，`app` 用数据库迁移工具 Flyway 在空库执行
[V1__schema.sql](../../server/schema/src/main/resources/db/migration/V1__schema.sql) 并写入测试管理员，不预置模型服务商、模型或 Agent。已执行版本记录在 `flyway_schema_history`。

Compose 卷键为 `kk-studio-postgres`、`kk-studio-minio` 与
`kk-studio-execution-exits`（App 实例独占的写前日志目录，不与其它实例共享）；
默认 project `kk-studio-local` 下的 Docker 卷名分别为
`kk-studio-local_kk-studio-postgres`、`kk-studio-local_kk-studio-minio` 与
`kk-studio-local_kk-studio-execution-exits`。
普通启动与 `down` 都保留已有卷；启动不会重建健康的 PostgreSQL 或清空 S3 对象。
`dev`/`e2e` 的 profile 与 seed 对应关系见
[Schema 模块](../../docs/server/schema.md)，生产 profile 见[部署与运行](../../docs/operations/deployment.md)。

## 更新与数据保护

更新前先比对两个版本的 `V1__schema.sql`。**基线有变化时没有增量迁移，重新构建镜像不会升级旧库。** 要保留业务数据就停在原版本，切勿跳过 Flyway 校验或删卷。基线一致时也要先停止写入，备份数据库、对象存储、退出确认卷和运行配置，再使用同一 Compose project 重新构建并启动 App：

```bash
docker compose -f deploy/local/compose.yaml up -d --build --wait
curl -fsS http://127.0.0.1:8080/actuator/health
```

该命令保留命名卷。健康通过后检查界面与预签名上传/下载；Flyway 校验失败时保留数据并排查
schema 差异。需要恢复或建立空库时按[部署维护流程](../../docs/operations/deployment.md#恢复与重建)
执行，不能用删除卷代替备份和恢复。

## 停止与清理

先结束任务并保存文件。日常停机用以下命令删除容器与宿主端口映射，保留三个命名卷。`app` 的停止宽限期为 120 秒，请等待命令结束。独立安装的 Daemon 不受 Compose 管理。

```bash
docker compose -f deploy/local/compose.yaml down
docker compose -f deploy/local/compose.yaml ps -a
```

列表应不再显示本项目的容器。Linux 上还可检查原端口是否仍有监听（按实际映射调整）：

```bash
ss -ltnp '( sport = :8080 or sport = :8081 or sport = :5432 or sport = :9000 )'
```

**仅在确认本项目全部数据可丢弃时**，才用 `docker compose -f deploy/local/compose.yaml down -v`。它不再询问确认，会删除 PostgreSQL、MinIO 和退出确认卷，没有独立备份就无法恢复。下次启动从空库重新执行 Flyway 并初始化存储桶。不要用它升级或排查连接问题。

## 常见问题

| 现象 | 处理 |
| --- | --- |
| `minio-init` 非零退出 | 检查 `minio` 是否健康，再查 `minio-init` 日志及存储桶、凭据配置；初始化失败会阻止 `app` 启动 |
| 主站能登录，IDE 打不开 | 核对环境是否就绪、`KK_STUDIO_IDE_ORIGIN` 的主机名是否与主站一致、端口是否匹配 IDE 宿主映射 |
| `--wait` 超时，`app` 一直 unhealthy | 先看 `docker compose -f deploy/local/compose.yaml logs app postgres`；确认 PostgreSQL health 通过后再看 `/actuator/health` |
| 宿主端口被占用 | 用 `KK_STUDIO_APP_PORT` / `KK_STUDIO_IDE_PORT` / `KK_STUDIO_PG_PORT` / `KK_STUDIO_S3_PORT` 改映射，避免影响其它栈 |
| 浏览器里图片或附件加载失败 | 检查 `KK_STUDIO_S3_PUBLIC_HOST` 是否可从浏览器访问，预签名 URL 使用该主机名 |
| 改过 PostgreSQL 配置后连接失败 | 先看 `ps` 与 `logs postgres app`。`KK_STUDIO_PG_HOST/PORT` 仅改宿主映射；`DATABASE/USER/PASSWORD` 是空卷初始化值，不会修改已有数据库。先恢复匹配旧卷的连接配置；确需改库名、角色或密码时，由数据所有者按 PostgreSQL 管理流程处理，不用 `down -v` 排错 |
| 需要真实 Provider 的 E2E | 不在本栈执行；从宿主运行 `./scripts/dev/verify/e2e/run.sh --real`，见[测试、E2E 与 CI](../../docs/dev/testing-and-ci.md) |

隔离的存储与会话测试栈见 [deploy/test](../test/README.md)。
