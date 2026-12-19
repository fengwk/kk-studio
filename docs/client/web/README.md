# Client Web

浏览器把协作空间里的会话、画布和托管 IDE 放在同一个工作台里。你可以一边与 Agent 对话，一边检查它改过的文件。三个窗格共用登录身份，但各自保存和恢复的内容不同。

```mermaid
---
title: 页面分层
---
flowchart TD
  A["App · 进入空间，管理登录"]:::info
  F["Features · 工作台与设置"]
  P["Platform · 订阅变化，连接宿主机"]
  S["Shared · 接口、控件与通用库"]:::ok
  A --> F --> P --> S
```

## 登录后怎样开始工作

**App** 检查登录状态，按路由加载页面，在启动时固定编译期扩展。进入空间路由时创建独立的查询缓存，离开时清空，避免把上一个空间的查询结果显示在当前目录下。

**Features** 按用户操作分为两组：

- [设置与个人目录](settings-and-catalog.md)：管理账号、模型提供商、Agent、执行环境和插件，同步配置。若空间里已有可用的共享 Agent 和已就绪的环境，可以直接开始创建会话。
- [工作台与窗格](workspace-and-panes.md)：从目录打开会话和画布，拆分窗格，查看执行进度，连接 IDE。浏览器维护布局和未发送的草稿，Server 保存对话历史与画布版本，工作目录和进程则在执行环境中。

## 为什么刷新后还能接着看

**Platform** 在同一标签页内复用一条事件连接。空间目录首次打开就从这条连接取快照，画布则根据版本通知读取内容。临时附件和 IDE 实时数据另走浏览器与执行环境之间的加密通道。不同资源如何在断线后补齐，见[传输、契约与事件通道](transport-and-events.md)。

**Shared** 封装 HTTP 请求、服务端生成的接口和 Protobuf 类型、版本冲突处理。各窗格共用中英文文案、快捷键和自建组件；[设计系统](design-system.md)规定控件、样式和交互规则，包括用共享选择器代替原生 `<select>`。

## 代码如何组织

[浏览器应用](../../../client/web/package.json)使用 React 19、TypeScript、Vite 和 TanStack Query。图中箭头表示依赖方向。下层不能反向引用上层；ESLint 只允许业务模块通过白名单入口相互引用，并检查依赖无环。

| 层 | 源码中的分工 |
| --- | --- |
| L4 `app` | 路由、登录、缓存隔离与扩展装配 |
| L3 `features` | 工作台含 `chat-space`、`thread`、`canvas`、`environment`；个人设置含 `account`、`catalog`、`settings`、`extensions` |
| L2 `platform` | `app-events` 可调用 `mux`，反向依赖禁止；`workbench` 提供全局弹窗挂载点，`extensions` 提供只读扩展注册表 |
| L1 `shared` | `api`、`conflict`、`ui`、`i18n`、`shortcuts` 和 `lib` 提供通用功能，不依赖第三方 UI 组件库 |

---

上级：[系统设计](../../system-design.md)
