"""Focused negative and contract tests for the KK Studio Dark theme compiler and checks."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))

import check  # noqa: E402
from build import build_to_output  # noqa: E402
from theme_compiler import (  # noqa: E402
    ThemeCompileError,
    resolve_color_expr,
    rgba_to_hex,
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

    def test_rejects_relative_build_output(self) -> None:
        # Test intent: build script enforces explicit absolute --output directories.
        with self.assertRaises(ThemeCompileError):
            build_to_output(Path("relative/out"))

    def test_manifest_gate_rejects_executable_keys(self) -> None:
        # Test intent: declarative manifest validation fails closed if executable or dependency keys appear.
        bad_manifest = {
            "publisher": "kk-studio",
            "name": "kk-studio-theme-preview",
            "version": "0.1.0",
            "contributes": {
                "themes": [
                    {"id": "KK Studio Dark", "label": "KK Studio Dark", "uiTheme": "vs-dark", "path": "./themes/kk-studio-dark.json"}
                ]
            },
            "main": "./extension.js",
        }
        with self.assertRaises(AssertionError):
            check.verify_manifest(bad_manifest, "fixture")

    def test_full_check_passes_end_to_end(self) -> None:
        # Test intent: the checked-in theme source and vendored Dark Modern syntax pass every verification gate.
        summary = check.run_checks()
        self.assertGreaterEqual(summary["colorCount"], 300)
        self.assertEqual(summary["tokenColorRules"], 65)

    def test_live_vscode_registry_rejects_unknown_color_id(self) -> None:
        # Test intent: live VS Code registry parser does not include made-up color keys.
        if check.DEFAULT_VSCODE_APP.is_dir():
            ids = check.extract_live_vscode_color_ids(check.DEFAULT_VSCODE_APP)
            self.assertIn("editor.background", ids)
            self.assertNotIn("kkStudio.nonExistentKey", ids)


if __name__ == "__main__":
    unittest.main()
