# HTTP 与安全边界规格

排查 HTTP 请求被拒时，先核对请求发往主站还是 IDE 站点，再检查请求来源、登录身份和角色。通过这些检查并不授予空间成员资格。浏览器可调用的路由和数据类型见从 Server 接口生成的 [`contracts.ts`](../../../client/web/src/shared/api/generated/contracts.ts)。

## Servlet Filter 顺序与放行契约

| 顺序 | 边界层 | 生效范围与精确规则 |
| --- | --- | --- |
| `HIGHEST_PRECEDENCE + 10` | IDE 源隔离（`REQUEST, ERROR`，归属 IDE 模块） | 独立 IDE 源仅服务 Server 内嵌 `ide-static/` 的 `/ide-static/<ver>/lib/vscode/**`（1 年 `immutable` 本地直出）并代理 `/ide/{environmentId}/{viewId}/**` 至目标 Environment，拒绝其余路径与 WS 升级（404）；主站源拒绝 `/ide/**` 与 `/ide-static/**`（404） |
| `HIGHEST_PRECEDENCE + 10` | Frontend 编译产物托管（`classpath:/static/`） | 对入口页外壳路由（GET 前端子路由及 HEAD `/`、`/index.html`）返回 `Cache-Control: no-cache`；对带哈希的 `/assets/**` 返回 `max-age=31536000, public, immutable`；前端路由回落要求路径末段不含扩展名，并排除 `/api/`、`/actuator/`、`/ws/`、`/ide/`、`/internal/` |
| `HIGHEST_PRECEDENCE + 20` | 账号、同源与角色门禁 | 全部 `/api/**` 设置 `Cache-Control: no-store`；依次执行无 Cookie 放行 → 精确 `Origin` 校验 → LoginSession Cookie 认证 → 管理员路径检查 |

### 认证与角色路径规则

[账号过滤器](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/StudioAccountFilter.java)按下列顺序处理。已放行的请求不进入后续步骤。

1. **宿主安装与绑定**：`POST /api/daemon/bind` 与 `GET/HEAD /api/platform/environments/{uuid}/(install|uninstall)-script` 不检查浏览器 `Origin` 和登录 Cookie。绑定接口仍须核验一次性绑定码。
2. **精确 `Origin` 校验**：`/ws/client` 及剩余非 `GET/HEAD` 的 `/api/**` 请求都要检查，包括登录。不符返回 **403**（`code=forbidden`，`reason=INVALID_ORIGIN`）。
3. **会话认证**：`POST /api/auth/login` 通过来源检查后进入登录处理。其余 `/api/**` 与 `/ws/client` 要求有效登录 Cookie，失败返回 **401**（`code=unauthorized`，`reason=NOT_AUTHENTICATED`）。
4. **管理员门禁（`ADMIN`）**：`/api/users/**`、`/api/admin/**` 及 `/api/platform/**` 要求 `ADMIN` 角色（失败返回 **403**（`code=forbidden`，`reason=ADMIN_REQUIRED`）），以下个人作用域与只读目录路径除外：
   - 个人作用域：`/api/platform/{environments,storage/uploads,providers,models,agents,skill-repositories}/**`
   - 只读摘要与目录：`GET/HEAD /api/platform/{environment-summaries,settings/image-input,tools,model-catalog}`

## HTTP 路由前缀归属

| 路径前缀 | 归属域 | 主要职责 |
| --- | --- | --- |
| `/actuator/health` | Web 健康检查 | 进程与对象存储健康探针 |
| `/api/auth/**`、`/api/users/**` | Platform 账号域 | 内置登录、改密、登出与管理员用户管理 |
| `/api/platform/**`、`/api/me/**`、`/api/daemon/bind` | Platform 资产与设置域 | Provider/Model/Agent 目录、技能库、Environment 管理与绑定、上传、系统设置、插件与配置同步 |
| `/api/harness/**` | Platform 执行适配层 | 会话历史、线程控制、回合提交、交互审批、资源访问与调试 |
| `/api/chat-spaces/**` | ChatSpace 产品 | 空间、成员、资产共享、目录树、附件归档与定时排期 |
| `/api/canvas/**` | Canvas 产品 | 画布快照、命令批、资源预签名地址与 Function 运行 |
| `/api/ide/**`、`/ide-static/**`、`/ide/{envId}/{viewId}/**` | IDE 产品 | 视图管理 API；独立 IDE Origin 下 `/ide-static/**` 本地直出 VS Code 核心静态文件，`/ide/**` 代理至目标 Environment |

## 严格 JSON 与并发契约

- **载荷上限**：公开 JSON 请求单次有界流式解析上限 **32 MiB**；超限返回 **413 `validation`** 固定文案且不回显输入。
- **编解码约束**：启用重复键检测、禁止未知字段、禁止标量强转与尾随内容；时间戳统一 epoch 毫秒，`Long` 以无前导零非负十进制字符串传输，金额等精确十进制字段按字符串传输，默认省略 `null`（`NON_NULL`），并基于 `@Nullable` 类型注解递归校验必填性。
- **NUL 拒绝**：请求体 JSON 树中任意字符串值或对象键含 `U+0000` 时返回 **400 `validation`**，`detail` 为完整字段路径加 `must not contain NUL`（与必填校验同一路径格式，例如 `contents[0].text must not contain NUL`、`answer.response.note must not contain NUL`），不静默修改提交内容。`/api/**` 的查询参数值含 `U+0000` 时同样返回 400，`detail` 为参数名加 `must not contain NUL`；路径中的 `%00` 由 Jetty 直接返回 400。内部节点通道不经过这些检查。
- **并发与前置条件**：常规平台与协作空间资源写接口使用 `expectedVersion`（冲突返回 **409 `version_conflict`**），ChatSpace 画布重命名与删除使用 `expectedRevision`（冲突返回 **409 `version_conflict`**）。Canvas 命令批（`/api/canvas/canvases/{canvasId}/commands`）采用命令级字段前置条件（冲突返回 **409 `conflict`**，`reason = CANVAS_COMMAND_CONFLICT`），Function 运行以 `expectedVersion` 校验定义指纹（冲突返回 **409 `conflict`**）。

## 统一错误响应（RFC 9457）

接口异常处理器返回 `application/problem+json`，包含本地化 `title`（`en-US` / `zh-CN`）、HTTP `status`、稳定 `code` 和脱敏 `detail`。`reason` 有值时才返回，`errors` 为空时省略。发生版本冲突时，`errors` 提供 `expectedVersion` 与 `actualVersion`。

| `code` | HTTP 状态 | 典型语义 |
| --- | --- | --- |
| `validation` | 400 / 405 / 406 / 413 / 415 / 422 | 参数、Schema、取消操作、媒体类型/方法不匹配或请求体超限校验失败 |
| `unauthorized` | 401 | 未登录、会话失效或节点内部认证失败 |
| `forbidden` | 403 | 权限不足、非管理员或同源校验失败 |
| `not_found` | 404 | 资源不存在或对当前成员不可见 |
| `version_conflict` / `conflict` / `duplicate` / `in_use` | 409 | CAS 版本冲突、业务态冲突、重名或被引用 |
| `unavailable` | 409 / 503 | 依赖资源不可用（领域异常返回 409，服务级不可用返回 503） |
| `upstream_failed` | 502 / 504 | 上游模型或外部服务失败或超时 |
| `internal` | 500 | 未预期内部错误 |

## 安全与网络隔离硬约束

- 系统 `ADMIN` 仅管理账号与全局系统设置，不享有任何协作空间访问或管理特权。
- Server 发起外部出站请求默认拦截私网地址并执行 DNS Pinning。
- 凭据写入与配置同步端点返回 `Cache-Control: no-store`。不得在错误响应、配置查询或运行日志中回显密钥、令牌或原始非法输入。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[HTTP 与安全边界](http-boundary.md) · [Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
