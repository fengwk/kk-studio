# Frontend：设计系统

Frontend 不引入第三方 UI 组件库，全部页面共用一套三层 CSS 变量体系（Token）、自动化样式门禁与 [`shared/ui/`](../../../frontend/src/shared/ui) 共享组件库，确保多窗格工作台在紧凑密度下视觉一致、无样式冲突。

## 三层 CSS Token 体系

样式基线定义于 [`styles.css`](../../../frontend/src/styles.css)，自底向上严格分三层：

1. **原始调色板层（`--palette-*`）**：只允许在 `:root` 的 `@palette` 区块内定义原始色值，**业务与组件样式严禁直接引用 `--palette-*`**。
2. **语义 Token 层**：把颜色按用途命名，让主题切换和无障碍适配统一生效：
   - **表面与层级**：`--bg`、`--stage-bg`、`--surface`（含 `-hover` / `-active` / `-raised` / `-overlay` / `-glass`）、`--control`、`--scrim`；
   - **前景与边框**：`--fg`、`--fg-muted`、`--fg-on-accent`、`--border`（含 `-hover` / `-accent`）；
   - **强调、焦点与语义状态**：`--accent`、`--focus`（全局 1 px 焦点环，高对比度模式下回退 `Highlight`）、`--success` / `--warning` / `--danger` / `--info`（各自含 `-soft` / `-border`）与 `--shadow-sm/md/lg/drawer`。
3. **标尺与组件几何层**：全局统一尺寸标尺，组件 CSS 只定义局部布局变量并复用标尺：
   - 间距 `--space-1..6` + `--space-8`（4 px 步进）；字号 `xs/sm/md/lg/xl`（`12 / 13 / 15 / 20 / 24 px`）；正文行高 `1.5`；
   - 控件高度 `--control-h: 32px`、紧凑 `28px`、行高 `28px`、触控目标 `44px`；圆角 `4 / 6 / 8 / 12 / 999 px`；
   - 动效 `120ms / 180ms`（尊重系统减弱动画偏好自动归 `0ms`）；全局层级 `--z-raised(20)` 至 `--z-toast(200)`（局部堆叠限定 `-10..10`）。

## 自动化样式门禁与交互规范

样式一致性由 [`check-css.mjs`](../../../frontend/scripts/check-css.mjs)（`npm --prefix frontend run lint:css`）与 Token 测试双重守护：

| 门禁类别 | 核心拦截规则 |
| --- | --- |
| **硬性禁止** | 未声明变量、带 fallback 的 `var()`、在调色板区块外出现原始色值（hex/`rgb()`/`hsl()`/`oklch()`）或直接引用 `--palette-*`、脱离字号标尺、越界 `z-index`、生产代码使用原生 `<select>` |
| **共享组件归属** | `shared/ui/` 内控件、卡片、数据展示与弹窗的非通用类名禁止在其他样式表中覆写 |
| **历史债务只降不增** | 通过 [`check-css-baseline.json`](../../../frontend/scripts/check-css-baseline.json) 按文件锁定非标尺间距、阴影、`outline`、`transition-all` 与 `!important` 数量 |

- **焦点与加载分级**：通过 `data-ui-focus` 属性统一控制全局焦点环；加载态严格分 6 级（整页 `PageLoading`、区块 `LoadingIndicator`、行内 `LoadingSpinner`、按钮 `loading`、首载骨架 `ResourceCardSkeleton`、懒加载弹窗 `DialogLoading`），`StateBlock` 只用于空态与错误态。
- **文案、时间与冲突提示**：弹窗标题统一用「动作或对象：名称」，时间统一 `YYYY-MM-DD HH:mm`（诊断时间线到秒）。国际化词条按 16 份业务词典文件存放在 [`shared/i18n/catalogs/`](../../../frontend/src/shared/i18n/catalogs)（支持 `zh-CN` / `en-US`），乐观锁冲突统一走共享冲突展示组件。

## 共享组件库与图表渲染（[`shared/ui/`](../../../frontend/src/shared/ui)）

| 目录 | 提供的共享能力 |
| --- | --- |
| `controls/` | 按钮、开关、自定义下拉选择器、各类输入框、搜索框、日期/时间、标签与键值对编辑、模型选择器、选项卡、字段校验与一键复制 |
| `cards/` | 统一资源卡片、响应式卡片栅格、骨架屏、资源页骨架与可重复条目卡片 |
| `data/` & `layout/` | 标签徽章、等宽文本、键值对展示；页头、面板与工具栏 |
| `feedback/` | 各级加载指示器、空/错态占位块、新建入口卡片与轻提示 Toast |
| `overlays/` | 模态对话框、危险确认弹窗、重命名弹窗、弹出菜单、未保存变更拦截与 Escape 层级协调 |
| `markdown/` & `media/` | Markdown 渲染、带复制代码块、表格、受管资源 URI 渲染、图表块 `VizBlock` 与媒体灯箱 |

图表块 `VizBlock` 按需懒加载 `@fengwk/kchart` 渲染 `kchart` / `mermaid` / `layers` / `blocks` / `swimlane`，自动映射当前语义 Token 主题色并限制紧凑宽度不超过 **720 px**。

---

上级：[Frontend](README.md) · [系统设计](../../system-design.md)
