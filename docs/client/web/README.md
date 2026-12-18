# Client Web

Client Web 是 KK Studio Client 的浏览器单页应用实现，基于 React 19、TypeScript、Vite 与 TanStack Query 构建（源码 [`client/web/`](../../../client/web/package.json)，父目录 `client/` 为后续桌面端与移动端预留），不引入第三方 UI 组件库。层间依赖只允许沿 **L4 App → L3 Features → L2 Platform → L1 Shared** 向下；同层的跨 Feature 依赖必须无环。

```mermaid
---
title: Client Web 四层架构
---
block-beta
  columns 1

  App["L4 · App<br>根路由 · 空间缓存隔离 · 扩展装配"]:::info

  block:feat["L3 · Features（独立业务域）"]
    columns 4
    F1["chat-space"]
    F2["thread"]
    F3["canvas"]
    F4["environment"]
    F5["catalog"]
    F6["settings"]
    F7["account"]
    F8["extensions"]
  end

  block:plat["L2 · Platform（客户端运行时）"]
    columns 4
    P1["app-events"]
    P2["mux"]
    P3["workbench"]
    P4["extensions"]
  end

  block:shared["L1 · Shared（通用基础与设计系统）"]
    columns 3
    S1["api"]:::ok
    S2["conflict"]:::ok
    S3["i18n"]:::ok
    S4["lib"]:::ok
    S5["shortcuts"]:::ok
    S6["ui"]:::ok
  end

  App --> feat
  feat --> plat
  plat --> shared
```

## 逐层职责

### L4 · App 入口层

负责应用根装配、懒加载路由分发、登录会话门禁与编译期扩展冻结；每次进入协作空间路由时创建独立查询缓存并在离开时清空，杜绝跨空间与跨账号缓存串读。

### L3 · Features 业务域

按产品领域拆分为两组模块。ESLint 禁止 Features 导入 App，仅允许白名单中的跨 Feature 入口，并在加载配置时检查白名单构成的依赖图无环：

- **协作工作台**（`chat-space`、`thread`、`canvas`、`environment`）：组织空间侧栏与目录树、二叉树多窗格布局、对话与工具审查、画布编辑及托管 IDE 窗格保活，详述见 [工作台与窗格](workspace-and-panes.md)。
- **账号、目录与设置**（`account`、`catalog`、`settings`、`extensions`）：组织登录与锁屏重登、个人目录（Provider / Model / Agent）、Environment 安装与管理、用户级插件及配置同步，详述见 [设置与个人目录](settings-and-catalog.md)。

### L2 · Platform 客户端运行时

提供与具体业务页面无关的客户端运行时能力，严禁反向依赖 App 或 Features：

- **实时事件与端到端传输**（`app-events`、`mux`）：管理 `/ws/client` 单连接事件推送、订阅对账与文件/IDE 授权信令，以及面向 Environment 的端到端加密多路复用传输与临时文件直传（`app-events` 依赖 `mux`，严禁反向依赖），详述见 [传输、契约与事件通道](transport-and-events.md)。
- **挂载槽与扩展注册表**（`workbench`、`extensions`）：提供全局弹窗挂载槽（`OverlayHost`）与编译期只读扩展注册表。

### L1 · Shared 通用基础与设计系统

严禁反向依赖 Platform、Features 或 App：

- **HTTP 契约与冲突处理**（`api`、`conflict`）：统一 HTTP 请求封装、服务端生成至 `api/generated/` 的接口与 Protobuf 契约以及并发版本冲突处理，详述见 [传输、契约与事件通道](transport-and-events.md)。
- **设计系统与通用库**（`ui`、`i18n`、`shortcuts`、`lib`）：提供共享 UI 组件、视觉与交互规范、语义样式 Token、中英文文案、全局快捷键与通用工具。不引入第三方 UI 组件库，详述见 [设计系统](design-system.md)。

## 关键架构约束

- **状态权威在服务端**：前端不保存权威业务状态或上游模型凭据；所有实时增量走单条长连接推送，首载、分页与断线缺口统一回读权威 HTTP 接口。
- **生成契约单一来源**：HTTP DTO 与 Protobuf 协议类型全部由服务端源码自动生成，通过自动化门禁保证前后端契约一致；生产代码禁用原生 `<select>`。
- **视图隔离与保活**：托管 IDE 运行在独立 Origin iframe 中；页面隐藏或切换路由时按连接与 DOM 状态区分临时保活与真实卸载，失权立即回收视图。

---

上级：[系统设计](../../system-design.md)
