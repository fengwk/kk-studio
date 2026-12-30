"""Focused negative and contract tests for the KK Studio Dark theme compiler and checks."""

from __future__ import annotations

import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))

import check  # noqa: E402
from build import build_to_output  # noqa: E402
from build_managed import CONTRIBUTION, THEME_PATH, apply_staged_runtime  # noqa: E402
from theme_compiler import (  # noqa: E402
    ThemeCompileError,
    compile_theme,
    resolve_color_expr,
    rgba_to_hex,
    theme_root_dir,
    validate_mapping_sources,
)


class ThemeCompilerAndCheckTests(unittest.TestCase):
    def test_css_var_and_color_mix_resolution(self) -> None:
        # Test intent: var() and color-mix(in srgb, ...) match CSS Color 4 premultiplied sRGB math.
        tokens = {
            "--palette-ink-900": "#101412",
            "--palette-green-400": "#71e79a",
            "--bg": "var(--palette-ink-900)",
            "--accent": "var(--palette-green-400)",
            "--accent-soft": "color-mix(in srgb, var(--palette-green-400) 13%, transparent)",
        }
        self.assertEqual(rgba_to_hex(resolve_color_expr("var(--bg)", tokens)), "#101412")
        self.assertEqual(rgba_to_hex(resolve_color_expr("var(--accent-soft)", tokens)), "#71e79a21")
        self.assertEqual(rgba_to_hex(resolve_color_expr("transparent", tokens)), "#00000000")

    def test_rejects_hardcoded_hex_and_palette_tokens_in_mapping(self) -> None:
        # Test intent: mapping source must reference only semantic tokens, never hex literals or --palette-*.
        css_tokens = {"--palette-ink-900": "#101412", "--bg": "var(--palette-ink-900)"}
        with self.assertRaises(ThemeCompileError):
            validate_mapping_sources({"colors": {"editor.background": "#101412"}}, css_tokens)
        with self.assertRaises(ThemeCompileError):
            validate_mapping_sources({"colors": {"editor.background": "var(--palette-ink-900)"}}, css_tokens)
        with self.assertRaises(ThemeCompileError):
            validate_mapping_sources({"colors": {"editor.background": "var(--missing)"}}, css_tokens)

    def test_compile_resolves_only_referenced_tokens_and_fails_on_invalid_referenced_token(self) -> None:
        # Test intent: compile_theme ignores unrelated non-color CSS tokens (e.g. --focus-offset)
        # while failing loudly if any CSS token referenced by the theme mapping cannot resolve.
        with tempfile.TemporaryDirectory(prefix="kk-theme-bad-token-") as tmp:
            tmp_path = Path(tmp)
            fake_repo = tmp_path / "repo"
            (fake_repo / "client" / "web" / "src").mkdir(parents=True)
            css = fake_repo / "client" / "web" / "src" / "styles.css"
            css.write_text(
                ":root {\n  --bg: not-a-color;\n  --focus-offset: 1px;\n}\n",
                encoding="utf-8",
            )
            fake_theme = tmp_path / "theme"
            shutil.copytree(theme_root_dir(), fake_theme)
            mapping_path = fake_theme / "src" / "kk-studio-dark.tokens.json"
            mapping = json.loads(mapping_path.read_text(encoding="utf-8"))
            mapping["colors"] = {"editor.background": "var(--bg)"}
            mapping_path.write_text(json.dumps(mapping), encoding="utf-8")
            with self.assertRaisesRegex(ThemeCompileError, "Unsupported CSS color expression: not-a-color"):
                compile_theme(fake_repo, fake_theme)

            css.write_text(css.read_text(encoding="utf-8").replace("not-a-color", "#101412"), encoding="utf-8")
            compiled = compile_theme(fake_repo, fake_theme)
            self.assertEqual(compiled.resolved_tokens, {"--bg": "#101412"})
            self.assertEqual(compiled.theme["colors"], {"editor.background": "#101412"})

    def test_rejects_relative_build_output(self) -> None:
        # Test intent: build script enforces explicit absolute --output directories.
        with self.assertRaises(ThemeCompileError):
            build_to_output(Path("relative/out"))

    def test_managed_stage_adds_only_native_theme_assets(self) -> None:
        # The fork owns startup, CSS and readiness behavior; staging adds only its native theme contribution.
        with tempfile.TemporaryDirectory(prefix="kk-managed-native-theme-") as tmp:
            runtime = Path(tmp)
            app = runtime / "lib/vscode"
            themes = app / "extensions/theme-defaults"
            shutil.copytree(theme_root_dir() / "vendor/theme-defaults", themes)
            (runtime / "package.json").write_text('{"version":"fixture-runtime"}', encoding="utf-8")
            (app / "package.json").write_text('{"version":"fixture-vscode"}', encoding="utf-8")
            (themes / "package.json").write_text(json.dumps({
                "contributes": {"themes": [{
                    "id": "Dark Modern", "label": "Dark Modern", "uiTheme": "vs-dark",
                    "path": "./themes/dark_modern.json",
                }]},
            }), encoding="utf-8")
            native_files = {
                "out/server-main.js": b"native palette and startup CSS\\n",
                "out/vs/code/browser/workbench/workbench.html": b"native startup background\\n",
                "out/vs/code/browser/workbench/workbench.js": b"native readiness event\\n",
            }
            for relative, content in native_files.items():
                target = app / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(content)

            evidence = apply_staged_runtime(runtime)
            manifest = json.loads((runtime / CONTRIBUTION).read_text(encoding="utf-8"))
            contribution, = [entry for entry in manifest["contributes"]["themes"] if entry["id"] == "KK Studio Dark"]
            theme = json.loads((runtime / THEME_PATH).read_text(encoding="utf-8"))
            self.assertEqual(contribution, {
                "id": "KK Studio Dark", "label": "KK Studio Dark", "uiTheme": "vs-dark",
                "path": "./themes/kk-studio-dark.json",
            })
            self.assertEqual(theme["name"], "KK Studio Dark")
            self.assertEqual(theme["type"], "dark")
            self.assertTrue(theme["tokenColors"])
            self.assertEqual(evidence["codeServerVersion"], "fixture-runtime")
            self.assertEqual(evidence["vscodeVersion"], "fixture-vscode")
            self.assertEqual(set(evidence["stagedFiles"]), {CONTRIBUTION.as_posix(), THEME_PATH.as_posix()})
            for relative, content in native_files.items():
                self.assertEqual((app / relative).read_bytes(), content)

    def test_managed_stage_rejects_existing_theme_without_mutation(self) -> None:
        # Refuse overlaying a theme twice before changing the native extension manifest.
        with tempfile.TemporaryDirectory(prefix="kk-managed-native-conflict-") as tmp:
            runtime = Path(tmp)
            app = runtime / "lib/vscode"
            themes = app / "extensions/theme-defaults"
            shutil.copytree(theme_root_dir() / "vendor/theme-defaults", themes)
            (runtime / "package.json").write_text('{"version":"fixture-runtime"}', encoding="utf-8")
            (app / "package.json").write_text('{"version":"fixture-vscode"}', encoding="utf-8")
            manifest_path = themes / "package.json"
            manifest_path.write_text(json.dumps({"contributes": {"themes": [
                {"id": "Dark Modern", "label": "Dark Modern", "uiTheme": "vs-dark", "path": "./themes/dark_modern.json"},
                {"id": "KK Studio Dark", "label": "KK Studio Dark"},
            ]}}), encoding="utf-8")
            before = manifest_path.read_bytes()
            with self.assertRaisesRegex(ThemeCompileError, "already exists"):
                apply_staged_runtime(runtime)
            self.assertEqual(manifest_path.read_bytes(), before)
            self.assertFalse((themes / "themes/kk-studio-dark.json").exists())

    def test_manifest_gate_rejects_executable_keys_and_wildcard_engine(self) -> None:
        # Test intent: declarative manifest validation fails closed on executable keys or wildcard engines.
        base_manifest = {
            "publisher": "kk-studio",
            "name": "kk-studio-theme-preview",
            "version": check.EXPECTED_PREVIEW_VERSION,
            "engines": {"vscode": "^1.148.0"},
            "contributes": {
                "themes": [
                    {
                        "id": "KK Studio Dark",
                        "label": "KK Studio Dark",
                        "uiTheme": "vs-dark",
                        "path": "./themes/kk-studio-dark.json",
                    }
                ]
            },
        }
        with self.assertRaisesRegex(AssertionError, "prohibited executable/dependency key present: main"):
            check.verify_manifest({**base_manifest, "main": "./extension.js"}, "fixture-main")
        with self.assertRaisesRegex(AssertionError, r"engines\.vscode must be"):
            check.verify_manifest({**base_manifest, "engines": {"vscode": "*"}}, "fixture-wildcard")

    def test_full_check_and_key_theme_behaviors(self) -> None:
        # Test intent: default snapshot check passes and compiled colors enforce key workbench hierarchy,
        # borderless raised inputs, accent-soft selections without blue lines, and semantic statuses.
        summary = check.run_checks()
        self.assertEqual(summary["registrySource"], "snapshot (VS Code 1.148.0)")
        self.assertFalse(summary["liveVscodeRegistryChecked"])
        self.assertEqual(summary["tokenColorRules"], 65)
        self.assertEqual(summary["semanticTokenColors"], 4)

        artifacts = compile_theme()
        colors = artifacts.theme["colors"]
        tokens = artifacts.resolved_tokens

        # Only referenced semantic tokens are present in resolved_tokens; unrelated tokens are omitted.
        self.assertIn("--bg", tokens)
        self.assertNotIn("--focus-offset", tokens)

        for key in (
            "editor.background",
            "welcomePage.background",
            "terminal.background",
            "panel.background",
            "tab.activeBackground",
        ):
            self.assertEqual(colors[key], "#0d0f0e")

        for key in ("sideBar.background", "activityBar.background", "statusBar.background"):
            self.assertEqual(colors[key], "#101412")

        for key in ("titleBar.activeBackground", "editorGroupHeader.tabsBackground"):
            self.assertEqual(colors[key], "#171c19")

        self.assertEqual(colors["input.background"], "#202723")
        self.assertEqual(colors["input.border"], "#00000000")
        # The workbench focus ring follows Studio's --focus token (moss), not the subtle border.
        self.assertEqual(colors["focusBorder"], "#7fa38c")

        for key in (
            "list.activeSelectionBackground",
            "menu.selectionBackground",
            "tab.selectedBackground",
        ):
            self.assertEqual(colors[key], "#71e79a21")

        for key in (
            "tab.activeBorderTop",
            "activityBar.activeBorder",
            "panelTitle.activeBorder",
            "terminal.tab.activeBorder",
        ):
            self.assertEqual(colors[key], "#00000000")

        self.assertEqual(colors["button.background"], "#71e79a")
        self.assertEqual(colors["button.foreground"], "#102015")
        self.assertEqual(colors["editorError.foreground"], "#f08585")
        self.assertEqual(colors["editorWarning.foreground"], "#f3ae67")
        self.assertNotIn("contrastBorder", colors)
        self.assertNotIn("contrastActiveBorder", colors)

    def test_live_vscode_registry_checks_version_and_rejects_unknown_id(self) -> None:
        # Exercise the live extractor deterministically without depending on an installed editor.
        with tempfile.TemporaryDirectory(prefix="kk-vscode-unsupported-") as tmp:
            fake_app = Path(tmp)
            (fake_app / "package.json").write_text(
                json.dumps({"version": "1.146.0"}), encoding="utf-8"
            )
            with self.assertRaises(AssertionError) as ctx:
                check.extract_live_vscode_color_ids(fake_app)
            self.assertIn("1.148.0", str(ctx.exception))

            (fake_app / "package.json").write_text('{"version":"1.151.1"}', encoding="utf-8")
            bundle = fake_app / "out/vs/workbench/workbench.desktop.main.js"
            bundle.parent.mkdir(parents=True)
            helper = 'function c$(k,v){return reg.registerColor(k,v)}'
            bundle.write_text(helper + helper, encoding="utf-8")
            with self.assertRaisesRegex(AssertionError, "Expected one registerColor"):
                check.extract_live_vscode_color_ids(fake_app)
            bundle.write_text(helper + 'c$("editor.background");other("kkStudio.nonExistentKey")', encoding="utf-8")
            version, ids = check.extract_live_vscode_color_ids(fake_app)
            self.assertEqual(version, "1.151.1")
            self.assertIn("editor.background", ids)
            self.assertNotIn("kkStudio.nonExistentKey", ids)
            with self.assertRaisesRegex(AssertionError, "Unknown VS Code color IDs"):
                check.run_checks(vscode_app=fake_app)

            snapshot = theme_root_dir() / "vendor/theme-defaults/vscode-color-ids.json"
            names = json.loads(snapshot.read_text(encoding="utf-8"))["colorIds"]
            bundle.write_text(helper + ''.join(f'c$({json.dumps(name)});' for name in names), encoding="utf-8")
            live_summary = check.run_checks(vscode_app=fake_app)
            self.assertTrue(live_summary["liveVscodeRegistryChecked"])
            self.assertIn(version, live_summary["registrySource"])


if __name__ == "__main__":
    unittest.main()
