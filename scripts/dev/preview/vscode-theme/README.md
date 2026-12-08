# KK Studio Dark — VS Code 主题预览包

纯声明式 VS Code 工作台主题预览（`kk-studio.kk-studio-theme-preview`，`0.1.1`，主题名称/ID：`KK Studio Dark`）。

## 范围、版本边界与现状

- **工作台色源唯一：** 颜色映射源码 [src/kk-studio-dark.tokens.json](src/kk-studio-dark.tokens.json) 仅引用 [frontend/src/styles.css](../../../../frontend/src/styles.css) `:root` 中的语义 token（`var(...)`、`color-mix(in srgb, ...)` 与 `transparent`），不维护第二套色板。
- **语法高亮继承：** 完整保留本地 vendored VS Code `1.148.0` `Dark Modern` / `Dark+` / `Dark (Visual Studio)` 语法高亮（`semanticHighlighting`、`tokenColors`、`semanticTokenColors`），不重新发明语法配色；`vendor/theme-defaults/` 保留完整来源元数据与 MIT 许可声明，构建与运行产物自包含，不引用本机 VS Code 安装路径。
- **工作台配色：** 编辑器和终端使用对话区底色，Explorer 和活动栏使用目录侧栏底色，状态栏使用状态行底色，标题栏和标签栏保留面板标题色。新布局的卡片边框使用统一分隔色；滚动条滑块提亮以贴近 KK Studio，保留透明度让下方的错误和搜索标记可见，隐藏概览标尺的分隔线。主题不修改图标、字体、尺寸或布局，只提供普通深色主题。
- **引擎边界：** 预览 VSIX 的 `engines.vscode` 限定为 `^1.148.0`。受管 `code-server` 使用同一映射，独立从固定发行归档核对 `1.149.0` 颜色注册表及内建语法，见[受管构建与浏览器验证](#受管构建与浏览器验证)。
- **验证范围：** 构建与检查脚本不安装、不启动 VS Code。底色衔接、分隔线和滚动条外观以本地视觉预览为准。

## 目录结构

- `src/kk-studio-dark.tokens.json`：语义 token 到 VS Code color IDs 的声明式映射源。
- `extension/`：纯声明式扩展清单与许可证/第三方声明（`package.json`、`README.md`、`LICENSE.txt`、`THIRD_PARTY_NOTICES.md`）。
- `vendor/theme-defaults/`：离线 vendored 的 VS Code `1.148.0` `dark_modern.json` -> `dark_plus.json` -> `dark_vs.json`、MIT 许可、来源校验清单 `PROVENANCE.json` 及 `1.148.0` 原生 color ID 快照 `vscode-color-ids.json`。
- `theme_compiler.py` / `build.py`：仅使用 Python 标准库（`zipfile` 等）离线编译并生成可复现构建产物。
- `check.py` / `test_theme.py`：定向校验与负向回归测试。
- [preview-settings.json](preview-settings.json)：隔离预览用的设置，不包含在 VSIX 中。

## 离线构建与定向校验

构建命令必须传入**绝对输出路径**：

```bash
OUT_DIR=$(mktemp -d)
python3 scripts/dev/preview/vscode-theme/build.py --output "$OUT_DIR"
```

输出目录将生成三份可复现产物：

1. `kk-studio-theme-preview-0.1.1.vsix`：可直接安装的纯声明式 VSIX 扩展包。
2. `kk-studio-dark.json`：完整可读、自包含的 VS Code Color Theme JSON。
3. `workbench.colorCustomizations.json`：仅包含 `"workbench.colorCustomizations"` 工作台配色段，可在保留现有语法主题的前提下单独启用 KK Studio 工作台配色。

运行定向校验（默认使用 `1.148.0` 原生 color ID 快照；仅在显式传入 `--vscode-app` 时对本机 VS Code `1.148.0` 解包运行校验，提取器依赖 `1.148.0` bundle 中的 minified 符号 `Ie`，不支持其他版本）：

```bash
python3 scripts/dev/preview/vscode-theme/check.py
python3 scripts/dev/preview/vscode-theme/check.py --vscode-app /usr/share/code/resources/app
python3 -B -m unittest scripts/dev/preview/vscode-theme/test_theme.py -v
```

## 受管构建与浏览器验证

Daemon 正式发行打包在校验并解包各平台上游运行时后，用 `build_managed.py --staged-runtime` 写入受管主题和启动接线，再生成最终归档。归档 smoke 使用随包 Node 检查主题的原生贡献、主题内容和启动及就绪接线标记，并执行随包 ripgrep。标记检查不启动工作台、不验证 T4 消息是否实际发出；消息行为由下方浏览器探针验证。

`build_managed.py` 使用 `daemon/runtime-manifest.json` 固定的 `4.149.0-kk.1` Linux AMD64 归档，先校验 SHA-256，再离线构建本地派生归档。工作台颜色仍来自同一份映射；任何未注册的映射键都会使构建失败。语法使用归档本身的 `Dark Modern → Dark+ → Dark (Visual Studio)`，不读取桌面预览的 vendor。派生归档添加 `theme-defaults` 声明式贡献，并接线原生启动配置与 HTML 模板。只处理校验通过的固定归档及唯一匹配的原生接线点，不改官方版本或 Daemon manifest，不含运行后 DOM 注入。

从仓库根目录运行（Python 3.12+）；两次输出在同一工具链下应逐字节一致：

```bash
TOOLS="$PWD/scripts/dev/preview/vscode-theme"
ROOT=$(mktemp -d)
ARCHIVE="$ROOT/official.tar.gz"
curl -fL -o "$ARCHIVE" 'https://github.com/fengwk/code-server/releases/download/v4.149.0-kk.1/code-server-4.149.0-kk.1-linux-amd64.tar.gz'
python3 -B "$TOOLS/build_managed.py" --archive "$ARCHIVE" --output "$ROOT/a"
python3 -B "$TOOLS/build_managed.py" --archive "$ARCHIVE" --output "$ROOT/b"
cmp "$ROOT/a/"*tar.gz "$ROOT/b/"*tar.gz
cmp "$ROOT/a/build-evidence.json" "$ROOT/b/build-evidence.json"
```

浏览器探针需要 Python Playwright、Chromium 和 Linux `unshare`/`ip`。它在只有 loopback 的网络命名空间内重新构建并运行候选，通过真实受管 view 路由访问工作台；工作区、用户配置和浏览器均使用隔离临时目录。输出的 JSON 带归档摘要、启动种子、工作台 JS 放行前的像素、设置隔离和 T4 消息的验证结果：

```bash
TMPDIR="$ROOT" unshare -Urn sh -c '
  ip link set lo up && python3 -B "$1/probe_managed.py" --archive "$2" --chromium /usr/bin/chromium
' sh "$TOOLS" "$ARCHIVE" > "$ROOT/probe-evidence.json"
```

显式工作区主题在同源、同浏览器上下文的不同 view 中交叉重载后分别生效；没有工作区覆盖的 view 仍共用用户级主题偏好。派生包的私有 view 路由用 `x-kk-managed-view: 1` 触发 `server-main.js` 的 KK 主题默认值、同源 `initialColorTheme` 和模板中的不透明背景。该背景只在工作台 DOM 创建前生效，普通请求无该规则，显式其他主题不使用 KK 原生种子。HTML 阶段无法得知尚未加载的用户或工作区偏好，显式浅色也可能先见受管启动底色；原生工作台仍按其选择呈现。探针在工作台模块被暂缓时分别采样受管页及普通页，并验证浅色工作台建立后不再命中启动背景。若产品要求按窗口选择不同主题，需将选择随 view 传入；可用每个 `.code-workspace` 的 `settings.workbench.colorTheme` 做窗口内覆盖，不能将选择写到共享的 `User/settings.json`。

派生包在原生 `Workbench.startup()` 首次布局后等待编辑器组的 `whenReady`，再向同源父窗发出一次 `kk-studio.ide.workbench-ready`。消息带受管路由通过 product configuration 传入的 `viewId` 和十进制 `bindingEpoch` 字符串，不读取浏览器查询参数。T4 不等待扩展激活或 iframe `load`。探针在隐藏的沙箱 iframe 中验证发送窗口、origin、布局时点和绑定身份，并检查普通工作台不发该消息。它不覆盖 Studio 接收端的遮罩时序，也不代替用户目检。

## 本地预览与安装方式

以下操作均由用户按需手动执行；请勿在评估时顺手修改字体、隐藏区域或全局 profile。

### 方式一：隔离目录预览（默认推荐，不改动用户配置）

在仓库根目录执行，`OUT_DIR` 指向 VSIX 所在目录。设置仅写入本次创建的临时目录：

```bash
PREVIEW=$(mktemp -d) &&
mkdir -p "$PREVIEW/data/User" &&
cp scripts/dev/preview/vscode-theme/preview-settings.json "$PREVIEW/data/User/settings.json" &&
code --user-data-dir "$PREVIEW/data" --extensions-dir "$PREVIEW/extensions" --install-extension "$OUT_DIR/kk-studio-theme-preview-0.1.1.vsix" &&
code --user-data-dir "$PREVIEW/data" --extensions-dir "$PREVIEW/extensions" --new-window
```

隔离预览选中 **KK Studio Dark**，将编辑器横、竖滚动条设为 10px，并使用紧凑布局。打开一份较长的文件对比滚动条；Explorer 和终端仍使用各自的原生宽度。只看配色时可省略 `cp`，启动后在 `Preferences: Color Theme` 中选 **KK Studio Dark**。

关闭预览窗口并等对应进程退出后，可删除本次创建的 `$PREVIEW` 目录。

### 方式二：安装到常用 VS Code

1. 安装 VSIX：
   ```bash
   code --install-extension "$OUT_DIR/kk-studio-theme-preview-0.1.1.vsix"
   ```
2. 选择主题：打开命令面板运行 `Preferences: Color Theme`，选择 **KK Studio Dark**。已选中旧版主题时名称不变；安装只更新配色，不调整滚动条宽度或布局。
3. **已有定制提示：** 若用户 `settings.json` 中已存在 `"workbench.colorCustomizations"`，其条目优先级高于主题包并会覆盖对应颜色；如需对比评估，请优先采用方式一隔离目录预览，或先**备份原 `settings.json` 并保留已有键值**后再按需合并，不要直接清空原有定制。
4. 撤销与卸载：通过 `Preferences: Color Theme` 切回原有主题（例如 `Dark Modern`），若备份过配置则恢复原 `settings.json`，再执行：
   ```bash
   code --uninstall-extension kk-studio.kk-studio-theme-preview
   ```

### 方式三：仅覆盖工作台颜色，保留原有语法主题

若希望保留当前使用的语法高亮主题，可将生成产物 `workbench.colorCustomizations.json` 中的颜色对象合并到个人 `settings.json`（先备份原有配置）。

- **影响范围提示：** 直接写入顶层 `"workbench.colorCustomizations": { ... }` 会作用于当前选中的任意主题（包括高对比度主题）。若需切换高对比度主题或切回其他主题，请先移除这组覆盖项，或使用主题限定块把覆盖限定在特定深色主题下，例如：

```json
{
  "workbench.colorCustomizations": {
    "[Dark Modern]": {
      "editor.background": "#0d0f0e"
    }
  }
}
```
