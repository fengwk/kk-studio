# KK Studio Dark — VS Code 主题预览包

纯声明式 VS Code 工作台主题预览（`kk-studio.kk-studio-theme-preview`，`0.1.0`，主题名称/ID：`KK Studio Dark`）。

## 范围、版本边界与现状

- **工作台色源唯一：** 颜色映射源码 [src/kk-studio-dark.tokens.json](src/kk-studio-dark.tokens.json) 仅引用 [frontend/src/styles.css](../../../../frontend/src/styles.css) `:root` 中的语义 token（`var(...)`、`color-mix(in srgb, ...)` 与 `transparent`），不维护第二套色板。
- **语法高亮继承：** 完整保留本地 vendored VS Code `1.148.0` `Dark Modern` / `Dark+` / `Dark (Visual Studio)` 语法高亮（`semanticHighlighting`、`tokenColors`、`semanticTokenColors`），不重新发明语法配色；`vendor/theme-defaults/` 保留完整来源元数据与 MIT 许可声明，构建与运行产物自包含，不引用本机 VS Code 安装路径。
- **普通深色主题定位：** 本主题（`uiTheme: "vs-dark"`）属于普通深色工作台主题，只覆盖工作台底色、布局分隔、列表/菜单/标签选中、输入框、按钮与常规状态色，不修改图标、字体、圆角或布局，**不对高对比度模式（High Contrast / forced-colors）作无障碍或可读性承诺**。
- **引擎与受管 runtime 边界：** 预览扩展的 `engines.vscode` 明确限定为 `^1.148.0`（对应本机校验的 VS Code `1.148.0`）。仓库受管 `code-server` runtime 当前使用 `1.146` 分支（见 `daemon/runtime-manifest.json` 的 `4.146.0-kk.1`），正式集成到 `code-server` 前须按 `1.146` 实际支持的颜色键单独核对与适配；**本机预览包校验通过不等于 `code-server` 已验证通过**。
- **当前验证边界：** 本包当前仅完成离线编译、静态校验与有限对比度检查，**尚未执行真实 VS Code 安装启动或视觉目检验收**。

## 目录结构

- `src/kk-studio-dark.tokens.json`：语义 token 到 VS Code color IDs 的声明式映射源。
- `extension/`：纯声明式扩展清单与许可证/第三方声明（`package.json`、`README.md`、`LICENSE.txt`、`THIRD_PARTY_NOTICES.md`）。
- `vendor/theme-defaults/`：离线 vendored 的 VS Code `1.148.0` `dark_modern.json` -> `dark_plus.json` -> `dark_vs.json`、MIT 许可、来源校验清单 `PROVENANCE.json` 及 `1.148.0` 原生 color ID 快照 `vscode-color-ids.json`。
- `theme_compiler.py` / `build.py`：仅使用 Python 标准库（`zipfile` 等）离线编译并生成可复现构建产物。
- `check.py` / `test_theme.py`：定向校验与负向回归测试。

## 离线构建与定向校验

构建命令必须传入**绝对输出路径**：

```bash
OUT_DIR=$(mktemp -d)
python3 scripts/dev/preview/vscode-theme/build.py --output "$OUT_DIR"
```

输出目录将生成三份可复现产物：

1. `kk-studio-theme-preview-0.1.0.vsix`：可直接安装的纯声明式 VSIX 扩展包。
2. `kk-studio-dark.json`：完整可读、自包含的 VS Code Color Theme JSON。
3. `workbench.colorCustomizations.json`：仅包含 `"workbench.colorCustomizations"` 工作台配色段，可在保留现有语法主题的前提下单独启用 KK Studio 工作台配色。

运行定向校验（默认使用 `1.148.0` 原生 color ID 快照；仅在显式传入 `--vscode-app` 时对本机 VS Code `1.148.0` 解包运行校验，提取器依赖 `1.148.0` bundle 中的 minified 符号 `Ie`，不支持其他版本）：

```bash
python3 scripts/dev/preview/vscode-theme/check.py
python3 scripts/dev/preview/vscode-theme/check.py --vscode-app /usr/share/code/resources/app
python3 -B -m unittest scripts/dev/preview/vscode-theme/test_theme.py -v
```

## 本地预览与安装方式

以下操作均由用户按需手动执行；请勿在评估时顺手修改字体、隐藏区域或全局 profile。

### 方式一：隔离目录预览（默认推荐，不改动用户配置）

使用 `mktemp -d` 创建仅当前用户可访问的私有临时目录：

```bash
PREVIEW_DATA=$(mktemp -d)
PREVIEW_EXTS=$(mktemp -d)
code --user-data-dir "$PREVIEW_DATA" --extensions-dir "$PREVIEW_EXTS" --install-extension "$OUT_DIR/kk-studio-theme-preview-0.1.0.vsix"
code --user-data-dir "$PREVIEW_DATA" --extensions-dir "$PREVIEW_EXTS"
```

在隔离窗口中按 `Ctrl+K Ctrl+T`（macOS 为 `Cmd+K Cmd+T`）或运行命令面板 `Preferences: Color Theme`，选择 **KK Studio Dark**。

**清理时机：** 必须先关闭预览窗口并确认对应的隔离 VS Code 进程完全退出后，再删除临时目录：

```bash
rm -rf "$PREVIEW_DATA" "$PREVIEW_EXTS" "$OUT_DIR"
```

### 方式二：安装到常用 VS Code

1. 安装 VSIX：
   ```bash
   code --install-extension "$OUT_DIR/kk-studio-theme-preview-0.1.0.vsix"
   ```
2. 选择主题：打开命令面板运行 `Preferences: Color Theme`，选择 **KK Studio Dark**。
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
    "[Default Dark Modern]": {
      "editor.background": "#101412"
    }
  }
}
```
