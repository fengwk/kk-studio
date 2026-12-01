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
from build_managed import build_managed  # noqa: E402
from managed_startup import replace_once  # noqa: E402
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
            (fake_repo / "frontend" / "src").mkdir(parents=True)
            (fake_repo / "frontend" / "src" / "styles.css").write_text(
                ":root {\n  --bg: not-a-color;\n  --focus-offset: 1px;\n}\n",
                encoding="utf-8",
            )
            fake_theme = tmp_path / "theme"
            shutil.copytree(theme_root_dir(), fake_theme)
            with self.assertRaises(ThemeCompileError):
                compile_theme(fake_repo, fake_theme)

    def test_rejects_relative_build_output(self) -> None:
        # Test intent: build script enforces explicit absolute --output directories.
        with self.assertRaises(ThemeCompileError):
            build_to_output(Path("relative/out"))

    def test_managed_build_rejects_unpinned_input_before_extracting(self) -> None:
        # A digest mismatch must fail before unpacking or creating the output directory.
        with tempfile.TemporaryDirectory(prefix="kk-managed-theme-unpinned-") as tmp:
            archive = Path(tmp) / "wrong.tar.gz"
            archive.write_bytes(b"not even a tar archive")
            output = Path(tmp) / "output"
            with self.assertRaisesRegex(ThemeCompileError, "Managed runtime SHA-256 mismatch"):
                build_managed(archive, output)
            self.assertFalse(output.exists())

    def test_managed_patch_rejects_missing_or_ambiguous_native_seams(self) -> None:
        # A changed minified layout must never be patched speculatively.
        for text in ("missing", "seam seam"):
            with self.subTest(text=text):
                with self.assertRaisesRegex(ThemeCompileError, "must occur exactly once"):
                    replace_once(text, "seam", "patch")
        self.assertEqual(replace_once("before seam after", "seam", "patch"), "before patch after")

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
        self.assertEqual(colors["focusBorder"], "#2b342f")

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
        # Test intent: live registry extractor rejects unsupported VS Code versions loudly and,
        # when local VS Code 1.148.0 is present, verifies native keys without missing or swallowing errors.
        with tempfile.TemporaryDirectory(prefix="kk-vscode-unsupported-") as tmp:
            fake_app = Path(tmp)
            (fake_app / "package.json").write_text(
                json.dumps({"version": "1.146.0"}), encoding="utf-8"
            )
            with self.assertRaises(AssertionError) as ctx:
                check.extract_live_vscode_color_ids(fake_app)
            self.assertIn("1.148.0", str(ctx.exception))

        if check.DEFAULT_VSCODE_APP.is_dir():
            ids = check.extract_live_vscode_color_ids(check.DEFAULT_VSCODE_APP)
            self.assertIn("editor.background", ids)
            self.assertNotIn("kkStudio.nonExistentKey", ids)
            live_summary = check.run_checks(vscode_app=check.DEFAULT_VSCODE_APP)
            self.assertTrue(live_summary["liveVscodeRegistryChecked"])


if __name__ == "__main__":
    unittest.main()
