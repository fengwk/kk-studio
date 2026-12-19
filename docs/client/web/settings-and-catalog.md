# Client Web：设置与个人目录

设置页（`/settings/:section`，源码入口 [`SettingsRoute.tsx`](../../../client/web/src/app/SettingsRoute.tsx)）收纳账号会话、界面偏好、个人资产目录（Provider / Model / Agent）、受管 Environment、用户级插件与配置同步，以及面向系统管理员的全局设置与用户管理。

## 账号会话与设置导航

- **登录与无损锁屏重登**：启动期通过 `GET /api/auth/me` 初始化登录态；未登录展示登录页。使用途中遇 HTTP `401 NOT_AUTHENTICATED` 或 WebSocket `4001` 时，弹出锁屏重登弹窗（底层内容设为 `inert` 防误操作、预填原用户名）：同账号重登保留未发草稿并刷新数据，切换其他账号则整页刷新隔离缓存。
- **三组设置侧栏**：

| 分组 | 路由段（`/settings/:section`） | 主要职责 |
| --- | --- | --- |
| **界面** | `preferences` | 语言切换（`en-US` / `zh-CN`）、快捷键清单与无 Agent 时的个人引导 |
| **个人** | `agents`、`models`、`providers`、`environments`、`plugins`、`sync` | 个人能力目录、受管环境卡片、个人插件管理与配置同步 |
| **系统（仅 `ADMIN`）** | `general`、`users` + 动态分类 | Studio 版本与部署信息、用户启停与改角色（内置防删最后管理员提示）以及由后端 Schema 驱动的 7 组全局系统设置 |

## 个人能力目录（Provider · Model · Agent）

源码位于 [`client/web/src/features/catalog`](../../../client/web/src/features/catalog)：

- **Provider**：创建时凭据可选填，编辑时显式区分 `KEEP` / `SET` / `CLEAR`；所有编辑弹窗关闭前均经未保存变更确认防误关。
- **Model 与 Model Group**：统一管理单模型与模型组（成员顺序、降级状态码与冷却秒数）。单模型表单支持变体排序、多档位价格预览、`models.dev` 分页检索与上游模型 ID 拉取。
- **目录表单草稿**：创建单模型或内置 Agent 时，尚无草稿绑定的字段可从当前目录取默认项。目录刷新不改写草稿，也不将默认项的变化标记为未保存编辑。若创建草稿中已有的绑定不再可用，需重新选择后再保存。
- **Agent 直接删除**：卡片直接提供「管理共享」「编辑」「删除」（无归档流程）。删除提交 `expectedVersion` 乐观锁；若仍被其他活跃 Agent 引用为子代理，服务端拒绝并在确认弹窗展示冲突原因，否则直接删除（仅有历史引用时后端自动软删并释放名称）。

## Environment 卡片管理与安装卸载

源码位于 [`client/web/src/features/environment`](../../../client/web/src/features/environment)：

- **在线拦截与离线直删**：每张卡片提供「安装或覆盖」「管理」「编辑」「删除」。点删除时：若环境仍在线，先弹窗引导去宿主机卸载；已离线才发起删除请求（提交途中若恢复在线，弹窗提示 `ENVIRONMENT_ONLINE`）。
- **能力缺失与配置诊断**：卡片直接标注主能力（`ide`、`file`、`exec`、`local-agent`）的协商结果与版本缺口（所有者原地可见一键升级按钮），并按表单区块逐项标出 `configurationProblems`。
- **安装与卸载向导**：支持 Linux / macOS / Windows——安装模式签发 30 分钟一次性绑定码（通过 `KK_STUDIO_BIND_CODE` 环境变量传递）并实时显示连接进度；卸载模式提供「同时删除本机卡片数据」勾选框（附风险提示）。
- **配置与运维弹窗**：创建后名称锁定并自动弹安装引导。编辑态支持 `relayOnly` 开关、备注与 Bash/代理配置、全局规则路径（最多 16 项）、Local Agent 并发数（1–128）以及 LSP/MCP 密钥补丁。管理弹窗提供在线更新、卸载、宿主信息与每 **10 秒**轮询的最近事件。

## 个人插件与配置同步

- **插件设置**（[`client/web/src/features/extensions`](../../../client/web/src/features/extensions)）：按当前登录用户经 `/api/me/plugins` 完全隔离。配置表单按后端 Schema 动态渲染；修改会影响凭据作用域的字段（如更换目标地址）时列出将被清除的密钥并强制勾选确认。只读连接检查由用户显式触发，同插件在途禁重入、按 `runId` 丢弃迟到响应。
- **配置同步**（[`client/web/src/features/settings/sync`](../../../client/web/src/features/settings/sync)）：个人配置支持按依赖闭包导出 YAML（自动排除所有密钥与令牌），导入分「预检分类 → 显式确认」两步，同名冲突默认不覆盖；管理员另提供系统设置同步入口（导出省略出站网络策略，导入保留本机配置）。

---

上级：[Client Web](README.md) · [系统设计](../../system-design.md)
