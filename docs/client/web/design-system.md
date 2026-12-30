# Client Web：设计系统

在工作台新增一个表单，先从[共享组件库](../../../client/web/src/shared/ui)选输入框、按钮和弹窗，再用统一的 CSS 变量（Token）调整布局。例如，字段报错时应使用 `--danger` 表示错误，而不是在页面里写一个具体的红色色值。应用自建通用控件，不引入整套第三方 UI 组件库。

例如，删除操作用[共享确认弹窗](../../../client/web/src/shared/ui/overlays/ConfirmActionModal.tsx)。业务页提供确认内容、回调与 `pending`，弹窗把初始焦点给取消按钮，把提交状态同时传给外层 `Dialog` 和操作按钮。不要只禁用确认按钮，否则用户仍可能从遮罩关闭弹窗。改交互时用[确认弹窗测试](../../../client/web/src/shared/ui/overlays/ConfirmActionModal.test.tsx)检查键盘、遮罩与焦点恢复。

## 三层 CSS Token 体系

样式基线定义于 [`styles.css`](../../../client/web/src/styles.css)，自底向上严格分三层：

1. **原始调色板层（`--palette-*`）**：只允许在 `:root` 的 `@palette` 区块内定义原始色值，**业务与组件样式严禁直接引用 `--palette-*`**。
2. **语义 Token 层**：当前界面采用深色主题。颜色按用途命名，组件复用相同的状态色和对比度设置，例如：
   - **表面与层级**：`--bg`、`--stage-bg`、`--surface`（含 `-hover` / `-active` / `-raised` / `-overlay` / `-glass`）、`--control`、`--scrim`；
   - **前景与边框**：`--fg`、`--fg-muted`、`--fg-on-accent`、`--border`（含 `-hover` / `-accent`）；
   - **强调、焦点与语义状态**：`--accent`、`--focus`（全局 1 px 焦点环，高对比度模式下回退 `Highlight`）、`--success` / `--warning` / `--danger` / `--info`（各自含 `-soft` / `-border`）与 `--shadow-sm/md/lg/drawer`。
3. **标尺与组件几何层**：全局统一尺寸标尺，组件 CSS 只定义局部布局变量并复用标尺：
   - 间距使用 `--space-1..6` 与 `--space-8`（4 px 步进），字号分 `xs/sm/md/lg/xl`（`12 / 13 / 15 / 20 / 24 px`），正文行高 `1.5`。
   - 控件高度固定为标准 `--control-h: 32px`、紧凑 `28px`、行高 `28px` 与触控目标 `44px`，圆角标尺为 `4 / 6 / 8 / 12 / 999 px`。
   - 动效时长为 `120ms / 180ms`（尊重系统减弱动画偏好自动归 `0ms`），全局层级从 `--z-raised(20)` 至 `--z-toast(200)`（局部堆叠限定 `-10..10`）。

## 加载、焦点与冲突提示

加载提示放在正在等待的区域。`StateBlock` 只用于空态与错误态，不用来表示加载。

| 等待范围 | 使用方式 |
| --- | --- |
| 整页或区块 | 整页用 `PageLoading`，区块用 `LoadingIndicator` |
| 单行或按钮 | 行内用 `LoadingSpinner`，按钮使用自己的 `loading` 状态 |
| 首次加载卡片或弹窗 | 资源卡片用 `ResourceCardSkeleton`，按需加载的弹窗用 `DialogLoading` |

通过 `data-ui-focus` 控制全局焦点环。带对象名的弹窗标题用「动作：名称」。设置、环境和对话的版本冲突用共享冲突组件展示，其他页面在原位置提示并重新读取。时间格式为 `YYYY-MM-DD HH:mm`，诊断时间线精确到秒。中英文（`zh-CN` / `en-US`）词条按业务维护在[翻译目录](../../../client/web/src/shared/i18n/catalogs)。

### 键盘操作与弹窗

[快捷键目录](../../../client/web/src/shared/shortcuts/shortcut-catalog.ts)按应用、对话和调试分组展示键位，不注册全局按键处理。实际行为由当前组件决定。例如对话输入框用 Enter 发送、Shift+Enter 换行，选择器展开后 Enter 确认选项。

- **选择器**：用共享 `Select` 代替原生 `<select>`。展开后用方向键移动，Esc 收起列表并将焦点还给触发按钮。
- **弹窗**：打开时聚焦指定控件，危险操作可用 `data-autofocus` 让「取消」先获得焦点。Tab 在最上层弹窗内循环；关闭时尽可能恢复原焦点。
- **关闭顺序**：Esc 先收起选择器或菜单，再次按下才关闭最上层弹窗。输入法组字时不关闭。提交期间设置 `pending`，阻止 Esc、点击遮罩或关闭按钮中断操作。

## 样式检查

样式与组件规范由 [`check-css.mjs`](../../../client/web/scripts/check-css.mjs)（`npm --prefix client/web run lint:css`）、[`eslint.config.js`](../../../client/web/eslint.config.js)（`npm --prefix client/web run lint`）与 [Token 测试](../../../client/web/src/styles.tokens.test.ts)共同检查。[浏览器布局测试](../../../client/web/browser-tests/shared-ui-visual.pw.ts)在不同视口和语言下核对选择器尺寸、弹窗按钮间距等实际布局。

| 门禁类别 | 核心拦截规则 |
| --- | --- |
| **CSS 硬性禁止（`lint:css`）** | 未声明变量、带 fallback 的 `var()`、在调色板区块外出现原始色值（hex/`rgb()`/`hsl()`/`oklch()`）或直接引用 `--palette-*`、脱离字号标尺、越界 `z-index` |
| **共享组件归属（`lint:css`）** | `shared/ui/` 内控件、卡片、数据展示与弹窗的非通用类名禁止在其他样式表中覆写 |
| **按文件限制例外（`lint:css`）** | 通过 [`check-css-baseline.json`](../../../client/web/scripts/check-css-baseline.json) 限定非标尺间距、阴影、`outline`、`transition-all` 与 `!important` 数量 |
| **原生控件拦截（`lint`）** | ESLint `no-restricted-syntax` 禁止生产源码使用原生 `<select>`，强制统一使用共享 `Select` 组件 |

## 共享组件与图表渲染

| 目录 | 提供的共享能力 |
| --- | --- |
| `controls/` | 按钮、开关、自定义下拉选择器、各类输入框、搜索框、日期/时间、标签与键值对编辑、模型选择器、选项卡、字段校验与一键复制 |
| `cards/` | 统一资源卡片、响应式卡片栅格、骨架屏、资源页骨架、空态与可重复条目卡片 |
| `data/` & `layout/` | 标签徽章、等宽文本、键值对展示；页头、面板与工具栏 |
| `feedback/` | 各级加载指示器、空/错态占位块、新建入口卡片与轻提示 Toast |
| `overlays/` | 模态对话框、危险确认弹窗、重命名弹窗、弹出菜单、未保存变更拦截与 Escape 层级协调 |
| `markdown/` & `media/` | Markdown 渲染、带复制代码块、表格、受管资源 URI 渲染、图表块 `VizBlock` 与媒体灯箱 |

图表前后的 Markdown 段共享顶层普通链接定义，同名时取首次定义。代码块、数学块里的同形文本不是定义，脚注和嵌套容器中的定义不跨段共享。流式追加改变链接定义时，含引用的旧段也会更新。

表格按当前表格的源码范围复制 Markdown，不复制整条消息。流式追加后复制最新内容；没有源码范围时不显示复制按钮。

[图表块 `VizBlock`](../../../client/web/src/shared/ui/markdown/VizBlock.tsx) 按需加载 `@fengwk/kchart` 渲染 `kchart` / `mermaid` / `layers` / `blocks` / `swimlane`，自动映射当前语义 Token 主题色并限制紧凑宽度不超过 **720 px**。相同源码、语法、界面语言和布局宽度可复用已生成的 SVG，避免窗格反复切换时重绘。

---

上级：[Client Web](README.md) · [系统设计](../../system-design.md)
