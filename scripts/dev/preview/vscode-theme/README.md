# KK Studio Dark — VS Code 主题预览包

纯声明式 VS Code 工作台主题预览（`kk-studio.kk-studio-theme-preview`，`0.1.0`，主题名称/ID：`KK Studio Dark`）。

## 范围与设计约定

- **工作台色源唯一：** 颜色映射源码 [src/kk-studio-dark.tokens.json](src/kk-studio-dark.tokens.json) 仅引用 [frontend/src/styles.css](../../../../frontend/src/styles.css) `:root` 中的语义 token（`var(...)`、`color-mix(in srgb, ...)` 与 `transparent`），不维护第二套色板。
- **语法高亮继承：** 完整保留本地 vendored VS Code `1.148.0` `Dark Modern` / `Dark+` / `Dark (Visual Studio)` 语法高亮（`semanticHighlighting`、`tokenColors`、`semanticTokenColors`），不重新发明语法配色；`vendor/theme-defaults/` 保留完整来源元数据与 MIT 许可声明，构建与运行产物自包含，不引用本机 VS Code 安装路径。
- **视觉边界：** 仅覆盖工作台底色、分隔边框、列表/菜单/标签选中、输入框、按钮与状态语义（保留 warning/error/info 语义）；不修改图标、字体、圆角、布局，不覆盖高对比度模式（`contrastBorder` / `contrastActiveBorder`），不含 `main`、`browser`、`activationEvents`、命令或外部依赖。

## 目录结构

- `src/kk-studio-dark.tokens.json`：语义 token 到 VS Code color IDs 的声明式映射源。
- `extension/`：纯声明式扩展清单与许可证/第三方声明（`package.json`、`README.md`、`LICENSE.txt`、`THIRD_PARTY_NOTICES.md`）。
- `vendor/theme-defaults/`：离线 vendored 的 VS Code `1.148.0` `dark_modern.json` -> `dark_plus.json` -> `dark_vs.json`、MIT 许可、来源校验清单 `PROVENANCE.json` 及原生 color ID 快照 `vscode-color-ids.json`。
- `theme_compiler.py` / `build.py`：仅使用 Python 标准库（`zipfile` 等）离线编译并生成可复现构建产物。
- `check.py` / `test_theme.py`：定向校验与负向回归测试。

## 离线构建与定向校验

构建命令必须传入**绝对输出路径**：

```bash
python3 scripts/dev/preview/vscode-theme/build.py --output /tmp/kk-studio-vscode-theme
```

输出目录将生成三份可复现产物：

1. `kk-studio-theme-preview-0.1.0.vsix`：可直接安装的纯声明式 VSIX 扩展包。
2. `kk-studio-dark.json`：完整可读、自包含的 VS Code Color Theme JSON。
3. `workbench.colorCustomizations.json`：仅包含 `"workbench.colorCustomizations"` 工作台配色段，可在保留现有语法主题的前提下单独启用 KK Studio 工作台配色。

运行定向校验（检查语义 token 解析、color ID 原生支持、Dark Modern 语法未改动、manifest 无可执行入口和依赖、包内 include 与 VSIX 结构、基本文字与主要按钮对比度 ≥ 4.5、多次构建 SHA-256 一致）：

```bash
python3 scripts/dev/preview/vscode-theme/check.py
python3 -B -m unittest scripts/dev/preview/vscode-theme/test_theme.py -v
```

## 本地预览与安装方式

以下操作均由用户按需手动执行；请勿在评估时顺手修改字体、隐藏区域或全局 profile。

### 方式一：隔离目录预览（推荐，不改动当前 VS Code 配置）

```bash
mkdir -p /tmp/kk-vscode-preview-data /tmp/kk-vscode-preview-exts
code --user-data-dir /tmp/kk-vscode-preview-data --extensions-dir /tmp/kk-vscode-preview-exts --install-extension /tmp/kk-studio-vscode-theme/kk-studio-theme-preview-0.1.0.vsix
code --user-data-dir /tmp/kk-vscode-preview-data --extensions-dir /tmp/kk-vscode-preview-exts
```

在隔离窗口中按 `Ctrl+K Ctrl+T`（macOS 为 `Cmd+K Cmd+T`）或运行命令面板 `Preferences: Color Theme`，选择 **KK Studio Dark**。预览结束后直接删除 `/tmp/kk-vscode-preview-data` 和 `/tmp/kk-vscode-preview-exts` 即可，不会影响原编辑器状态。

### 方式二：安装到当前 VS Code

1. 安装 VSIX：
   ```bash
   code --install-extension /tmp/kk-studio-vscode-theme/kk-studio-theme-preview-0.1.0.vsix
   ```
2. 选择主题：打开命令面板运行 `Preferences: Color Theme`，选择 **KK Studio Dark**。
3. **注意事项：** 如果用户 `settings.json` 中原本存在 `"workbench.colorCustomizations"`，其条目会覆盖主题包内对应颜色，导致效果偏差；如需完整看到 `KK Studio Dark`，请先备份并清空旧的 `"workbench.colorCustomizations"`。
4. 撤销与卸载：通过 `Preferences: Color Theme` 切回原有主题（例如 `Dark Modern`），再执行：
   ```bash
   code --uninstall-extension kk-studio.kk-studio-theme-preview
   ```

### 方式三：仅覆盖工作台颜色，保留原有语法主题

若希望保留当前正在使用的语法高亮主题，仅体验 KK Studio 的工作台底色、边框与控件配色，可将 `/tmp/kk-studio-vscode-theme/workbench.colorCustomizations.json` 中的 `"workbench.colorCustomizations"` 对象合并进个人 `settings.json`（撤销时移除对应键值即可）。
