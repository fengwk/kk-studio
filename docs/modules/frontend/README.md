# Frontend

Frontend 是 KK Studio Client 的浏览器单页应用实现，基于 React 19、TypeScript、Vite 与 TanStack Query 构建（源码 [`frontend/`](../../../frontend/package.json)），不引入第三方 UI 组件库。内部严格按 **L4 App → L3 Features → L2 Platform → L1 Shared** 单向向下分层。

```mermaid
---
title: Frontend 四层架构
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
    columns 3
    P1["workbench"]
    P2["mux"]
    P3["extensions"]
  end

  block:shared["L1 · Shared（通用基础与设计系统）"]
    columns 4
    S1["api"]:::ok
    S2["app-events"]:::ok
    S3["conflict"]:::ok
    S4["i18n"]:::ok
    S5["lib"]:::ok
    S6["shortcuts"]:::ok
    S7["ui"]:::ok
  end

  App --> feat
  feat --> plat
  plat --> shared
```

## 逐层职责

### L4 · App 入口层

负责应用根装配、懒加载路由分发、登录会话门禁与编译期扩展冻结；每次进入协作空间路由时创建独立查询缓存并在离开时清空，杜绝跨空间与跨账号缓存串读。

### L3 · Features 业务域

按产品领域拆分为两组独立模块，跨 Feature 依赖受 ESLint 静态白名单约束：

- **协作工作台**（`chat-space`、`thread`、`canvas`、`environment`）：组织空间侧栏与目录树、二叉树多窗格布局、对话与工具审查、画布编辑及托管 IDE 窗格保活，详述见 [工作台与窗格](workspace-and-panes.md)。
- **账号、目录与设置**（`account`、`catalog`、`settings`、`extensions`）：组织登录与锁屏重登、个人目录（Provider / Model / Agent）、Environment 安装与管理、用户级插件及配置同步，详述见 [设置与个人目录](settings-and-catalog.md)。

### L2 · Platform 客户端运行时

提供与具体业务页面无关的客户端运行时能力，严禁反向依赖 App 或 Features：包括多窗格布局树引擎（`workbench`）、面向 Environment 的端到端多路复用传输与临时文件直传（`mux`），以及编译期只读扩展注册表（`extensions`）。

### L1 · Shared 通用基础与设计系统

- **HTTP 契约与单连接事件通道**（`api`、`app-events`、`conflict`）：统一请求封装、服务端生成至 `api/generated/` 的接口与 Protobuf 契约、并发版本冲突处理以及 `/ws/client` 单连接事件与重连机制，详述见 [传输、契约与事件通道](transport-and-events.md)。
- **设计系统与通用库**（`ui`、`i18n`、`shortcuts`、`lib`）：零第三方依赖的共享 UI 组件库、视觉与交互规范、语义样式 Token、中英文文案、全局快捷键与通用工具，详述见 [设计系统](design-system.md)。

## 关键架构约束

- **状态权威在服务端**：前端不保存权威业务状态或上游模型凭据；所有实时增量走单条长连接推送，首载、分页与断线缺口统一回读权威 HTTP 接口。
- **生成契约单一来源**：HTTP DTO 与 Protobuf 协议类型全部由服务端源码自动生成，通过自动化门禁保证前后端契约一致；生产代码禁用原生 `<select>`。
- **视图隔离与保活**：托管 IDE 运行在独立 Origin iframe 中；页面隐藏或切换路由时按连接与 DOM 状态区分临时保活与真实卸载，失权立即回收视图。

---

上级：[系统设计](../../system-design.md)
