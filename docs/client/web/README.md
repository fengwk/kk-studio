# Client Web

用户工作台（Workbench）按账号组织标签（Tab）。一个标签可以并排放置不同协作空间（Space）的对话和多个独立的托管 IDE。Studio 模块保存标签顺序、标题、分屏和内容绑定；浏览器各自决定选中哪个标签、聚焦哪个窗格。

要从页面追到一次请求，先找路由装配了哪个业务模块，再沿依赖方向往下看：

```mermaid
---
title: 前端依赖
---
flowchart TD
  A["App<br>路由、登录与装配"] --> F["Features<br>工作台与设置"]
  F --> P["Platform<br>事件订阅与实时传输"]
  P --> S["Shared<br>请求器、组件与文案"]
  F --> S
```

普通 HTTP 请求可以直接调用 Shared。要让多个窗格同时看到更新，还需跟踪 Platform 的订阅和业务模块对缓存的写入。

## 登录、空间切换与工作台

**App**（[`src/app`](../../../client/web/src/app)）：启动时装配编译期扩展，检查登录状态，再按路由加载工作台或设置。浏览器通知和版本更新提示独立于页面；发现构建版本不一致时提示用户手动刷新。

[路由表](../../../client/web/src/app/router.tsx)把前两个入口交给 [工作台路由](../../../client/web/src/app/ChatSpaceRoute.tsx)，设置交给 [SettingsRoute](../../../client/web/src/app/SettingsRoute.tsx)。未匹配的路径显示不可用，不跳回首页。

| 入口 | 打开内容 |
| --- | --- |
| `/` | 优先选择当前账号最近访问且仍可见的空间，否则选列表首项。没有空间时仍打开工作台，可新建空间或进入设置 |
| `/spaces/:spaceId` | 核验成员资格后打开指定空间。通知链接带 `?thread=…` 时打开目录中的分支；IDE 的「在新标签页打开」在新浏览器页面追加工作台标签 |
| `/settings/:section` | 打开指定设置分区；从工作台进入时记录返回地址 |

**Features** 按用户操作分为两组：

- [设置与个人目录](settings-and-catalog.md)：管理账号、模型提供商、Agent、技能、执行环境和插件，同步配置。若本人有可用的自有或借入 Agent 和已就绪的环境，可以直接开始创建会话。
- [工作台与窗格](workspace-and-panes.md)：从目录打开会话，拆分窗格，查看执行进度，连接 IDE。浏览器保存对话草稿，Server 保存工作台布局和对话历史，工作目录和进程则在执行环境中。

## 数据加载与断线恢复

浏览器固定当前文档的部署身份，[应用级查询缓存](../../../client/web/src/app/providers.tsx)保存账号可访问的空间列表。工作台另建账号级 TanStack Query 缓存，并按空间隔离分支查询。切换目录保留缓存，空间失权时清空对应缓存，工作台卸载时全部清空。查询默认不自动重试，也不因窗口聚焦自动重读；成员资格等需要复核的数据由对应页面主动刷新。

**Platform** 在同一标签页内复用一条事件连接。空间目录首次打开就从这条连接取快照。临时附件和 IDE 实时数据另走浏览器与执行环境之间的加密通道。不同资源如何在断线后补齐，见[传输、契约与事件通道](transport-and-events.md)。

**Shared** 封装 HTTP 请求、服务端生成的接口和 Protobuf 类型、版本冲突处理。各窗格共用中英文文案、快捷键和自建组件；[设计系统](design-system.md)规定控件、样式和交互规则，包括用共享选择器代替原生 `<select>`。

## 技术选型与依赖方向

[浏览器应用](../../../client/web/package.json)使用 React 19、TypeScript、Vite 和 TanStack Query。下层不能反向引用上层；ESLint 只允许业务模块通过白名单入口相互引用，并检查业务模块白名单的依赖关系无环。

在 Platform 内，`app-events` 可调用 `mux`，后者不反向依赖事件模块。`workbench` 提供全局弹窗挂载点，`extensions` 提供只读扩展注册表。

例如修改空间切换，在 [App.test.tsx](../../../client/web/src/app/App.test.tsx) 核对两件事：成员资格读取失败不能凭缓存放行，正常切换空间不重建事件连接。从仓库根目录运行 `npm --prefix client/web test -- src/app/App.test.tsx`。下层页面的 Vitest 用例可替换命令末尾的文件路径。

---

上级：[系统设计](../../system-design.md)
