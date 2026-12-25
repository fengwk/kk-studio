# Client Web

浏览器把协作空间里的会话、画布和托管 IDE 放在同一个工作台里。你可以一边与 Agent 对话，一边检查它改过的文件。三个窗格共用登录身份，但各自保存和恢复的内容不同。

```mermaid
---
title: 前端架构
---
block-beta
  columns 1

  App["L4 · App<br>路由 · 登录 · 空间缓存隔离 · 扩展装配"]:::info

  block:feat["L3 · Features（工作台与设置）"]
    columns 4
    F1["chat-space"]
    F2["thread"]
    F3["canvas"]
    F4["environment"]
    F5["catalog"]
    F6["settings"]
    F7["account"]
    F8["extensions"]
    F9["skills"]
  end

  block:plat["L2 · Platform（客户端运行时）"]
    columns 4
    P1["app-events"]
    P2["mux"]
    P3["workbench"]
    P4["extensions"]
  end

  block:shared["L1 · Shared（通用库与设计系统）"]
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

## 登录、空间切换与工作台

**App** 挂载账号门禁检查登录状态，按路由加载页面，在启动时固定编译期扩展。进入空间路由时创建独立的查询缓存，离开时清空，避免把上一个空间的查询结果显示在当前目录下。

**Features** 按用户操作分为两组：

- [设置与个人目录](settings-and-catalog.md)：管理账号、模型提供商、Agent、技能、执行环境和插件，同步配置。若空间里已有可用的共享 Agent 和已就绪的环境，可以直接开始创建会话。
- [工作台与窗格](workspace-and-panes.md)：从目录打开会话和画布，拆分窗格，查看执行进度，连接 IDE。浏览器维护布局和未发送的草稿，Server 保存对话历史与画布版本，工作目录和进程则在执行环境中。

## 数据加载与断线恢复

**Platform** 在同一标签页内复用一条事件连接。空间目录首次打开就从这条连接取快照，画布则根据版本通知读取内容。临时附件和 IDE 实时数据另走浏览器与执行环境之间的加密通道。不同资源如何在断线后补齐，见[传输、契约与事件通道](transport-and-events.md)。

**Shared** 封装 HTTP 请求、服务端生成的接口和 Protobuf 类型、版本冲突处理。各窗格共用中英文文案、快捷键和自建组件；[设计系统](design-system.md)规定控件、样式和交互规则，包括用共享选择器代替原生 `<select>`。

## 技术选型与依赖方向

[浏览器应用](../../../client/web/package.json)使用 React 19、TypeScript、Vite 和 TanStack Query。图中箭头表示依赖方向。下层不能反向引用上层；ESLint 只允许业务模块通过白名单入口相互引用，并检查依赖无环。

在 Platform 内，`app-events` 可调用 `mux`，后者不反向依赖事件模块。`workbench` 提供全局弹窗挂载点，`extensions` 提供只读扩展注册表。

---

上级：[系统设计](../../system-design.md)
