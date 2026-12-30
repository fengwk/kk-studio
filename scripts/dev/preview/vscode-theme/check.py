#!/usr/bin/env python3
"""Targeted verification checks for the KK Studio Dark VS Code theme preview."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import tempfile
import zipfile
from pathlib import Path
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True

from build import build_to_output
from theme_compiler import (
    ThemeCompileError,
    VALID_HEX_RE,
    compile_theme,
    extract_upstream_syntax,
    find_repo_root,
    theme_root_dir,
)


SNAPSHOT_VSCODE_VERSION = "1.148.0"
EXPECTED_ENGINE = "^1.148.0"
EXPECTED_PREVIEW_VERSION = "0.1.1"
PROHIBITED_MANIFEST_KEYS = {
    "main",
    "browser",
    "activationEvents",
    "dependencies",
    "devDependencies",
    "peerDependencies",
    "optionalDependencies",
    "extensionDependencies",
    "extensionPack",
    "scripts",
}
CONTRAST_THRESHOLD = 4.5


def hex_to_rgba(hex_color: str) -> tuple[float, float, float, float]:
    value = hex_color.lstrip("#")
    r = int(value[0:2], 16) / 255.0
    g = int(value[2:4], 16) / 255.0
    b = int(value[4:6], 16) / 255.0
    a = int(value[6:8], 16) / 255.0 if len(value) == 8 else 1.0
    return (r, g, b, a)


def composite_over(fg_hex: str, bg_hex: str) -> tuple[float, float, float]:
    fr, fg, fb, fa = hex_to_rgba(fg_hex)
    br, bg, bb, ba = hex_to_rgba(bg_hex)
    if ba < 1.0:
        raise AssertionError(f"Expected opaque backdrop color, got {bg_hex}")
    return (
        fr * fa + br * (1.0 - fa),
        fg * fa + bg * (1.0 - fa),
        fb * fa + bb * (1.0 - fa),
    )


def relative_luminance(rgb: tuple[float, float, float]) -> float:
    def linearize(channel: float) -> float:
        return channel / 12.92 if channel <= 0.04045 else ((channel + 0.055) / 1.055) ** 2.4

    r, g, b = rgb
    return 0.2126 * linearize(r) + 0.7152 * linearize(g) + 0.0722 * linearize(b)


def contrast_ratio(fg_hex: str, bg_hex: str, backdrop_hex: str | None = None) -> float:
    effective_bg = composite_over(bg_hex, backdrop_hex) if backdrop_hex else hex_to_rgba(bg_hex)[:3]
    effective_bg_hex = "#{:02x}{:02x}{:02x}".format(
        round(effective_bg[0] * 255),
        round(effective_bg[1] * 255),
        round(effective_bg[2] * 255),
    )
    fg_rgb = composite_over(fg_hex, effective_bg_hex)
    l1 = relative_luminance(fg_rgb)
    l2 = relative_luminance(effective_bg)
    hi, lo = max(l1, l2), min(l1, l2)
    return (hi + 0.05) / (lo + 0.05)


def extract_live_vscode_color_ids(vscode_app: Path) -> tuple[str, set[str]]:
    if not vscode_app.is_dir():
        raise AssertionError(f"VS Code resources/app directory not found: {vscode_app}")

    app_pkg_path = vscode_app / "package.json"
    if not app_pkg_path.is_file():
        raise AssertionError(f"VS Code package.json not found at {app_pkg_path}")
    app_pkg = json.loads(app_pkg_path.read_text(encoding="utf-8"))
    app_version = app_pkg.get("version")
    match = re.fullmatch(r"1\.(\d+)\.\d+", str(app_version))
    if not match or int(match[1]) < 148:
        raise AssertionError(f"Unsupported VS Code app version {app_version!r}: expected {EXPECTED_ENGINE}")

    workbench_js = vscode_app / "out" / "vs" / "workbench" / "workbench.desktop.main.js"
    if not workbench_js.is_file():
        raise AssertionError(f"VS Code workbench bundle not found at {workbench_js}")
    text = workbench_js.read_text(encoding="utf-8")
    # Minification renames the helper independently of the extension's engine range.
    helpers = re.findall(r"\bfunction ([\w$]+)\([^)]*\)\{return [\w$]+\.registerColor\(", text)
    if len(helpers) != 1:
        raise AssertionError(f"Expected one registerColor helper in {workbench_js}, found {len(helpers)}")
    ids = set(re.findall(rf'(?<![\w$.]){re.escape(helpers[0])}\("([^"]+)"', text))
    if "editor.background" not in ids:
        raise AssertionError(f"Incomplete native color registry in {workbench_js}")
    extensions_dir = vscode_app / "extensions"
    if extensions_dir.is_dir():
        for pkg_path in sorted(extensions_dir.glob("*/package.json")):
            data = json.loads(pkg_path.read_text(encoding="utf-8"))
            colors = data.get("contributes", {}).get("colors", [])
            if not isinstance(colors, list):
                raise AssertionError(f"Expected list contributes.colors in {pkg_path}")
            for item in colors:
                cid = item.get("id")
                if not isinstance(cid, str) or not cid:
                    raise AssertionError(f"Invalid color contribution entry in {pkg_path}: {item!r}")
                ids.add(cid)
    return app_version, ids


def verify_manifest(manifest: dict, source_label: str) -> None:
    if manifest.get("publisher") != "kk-studio":
        raise AssertionError(f"{source_label}: unexpected publisher {manifest.get('publisher')!r}")
    if manifest.get("name") != "kk-studio-theme-preview":
        raise AssertionError(f"{source_label}: unexpected name {manifest.get('name')!r}")
    if manifest.get("version") != EXPECTED_PREVIEW_VERSION:
        raise AssertionError(f"{source_label}: unexpected version {manifest.get('version')!r}")
    engines = manifest.get("engines")
    if not isinstance(engines, dict) or engines.get("vscode") != EXPECTED_ENGINE:
        raise AssertionError(
            f"{source_label}: engines.vscode must be {EXPECTED_ENGINE!r}, got {engines!r}"
        )
    for key in sorted(PROHIBITED_MANIFEST_KEYS):
        if key in manifest:
            raise AssertionError(f"{source_label}: prohibited executable/dependency key present: {key}")
    contributes = manifest.get("contributes")
    if not isinstance(contributes, dict):
        raise AssertionError(f"{source_label}: missing contributes object")
    if set(contributes.keys()) != {"themes"}:
        raise AssertionError(
            f"{source_label}: contributes must contain only 'themes', got {sorted(contributes.keys())}"
        )
    themes = contributes["themes"]
    if not isinstance(themes, list) or len(themes) != 1:
        raise AssertionError(f"{source_label}: contributes.themes must contain exactly one theme")
    theme_entry = themes[0]
    if theme_entry.get("id") != "KK Studio Dark" or theme_entry.get("label") != "KK Studio Dark":
        raise AssertionError(f"{source_label}: theme id/label must be 'KK Studio Dark': {theme_entry}")
    if theme_entry.get("uiTheme") != "vs-dark":
        raise AssertionError(f"{source_label}: theme uiTheme must be 'vs-dark'")


def verify_vsix_package(vsix_path: Path, expected_syntax: dict) -> dict:
    with zipfile.ZipFile(vsix_path, mode="r") as zf:
        bad_member = zf.testzip()
        if bad_member is not None:
            raise AssertionError(f"Corrupt zip entry in {vsix_path}: {bad_member}")

        names = set(zf.namelist())
        required_files = {
            "[Content_Types].xml",
            "extension.vsixmanifest",
            "extension/package.json",
            "extension/README.md",
            "extension/LICENSE.txt",
            "extension/THIRD_PARTY_NOTICES.md",
        }
        missing = sorted(required_files - names)
        if missing:
            raise AssertionError(f"Missing required VSIX entries: {missing}")

        ct_root = ET.fromstring(zf.read("[Content_Types].xml"))
        registered_exts = {
            elem.attrib.get("Extension", "").lower()
            for elem in ct_root
            if elem.tag.endswith("Default")
        }
        for name in names:
            if name == "[Content_Types].xml":
                continue
            ext = Path(name).suffix.lstrip(".").lower()
            if not ext or ext not in registered_exts:
                raise AssertionError(f"VSIX entry extension missing from [Content_Types].xml: {name}")

        vsix_manifest = ET.fromstring(zf.read("extension.vsixmanifest"))
        ns = {"v": "http://schemas.microsoft.com/developer/vsx-schema/2011"}
        identity = vsix_manifest.find("./v:Metadata/v:Identity", ns)
        if identity is None:
            raise AssertionError("Missing Identity element in extension.vsixmanifest")
        if (
            identity.attrib.get("Id") != "kk-studio-theme-preview"
            or identity.attrib.get("Publisher") != "kk-studio"
            or identity.attrib.get("Version") != EXPECTED_PREVIEW_VERSION
        ):
            raise AssertionError(f"Unexpected Identity attributes: {identity.attrib}")

        for asset in vsix_manifest.findall("./v:Assets/v:Asset", ns):
            asset_path = asset.attrib.get("Path")
            if not asset_path or asset_path not in names:
                raise AssertionError(f"Declared VSIX asset missing from archive: {asset_path}")

        pkg = json.loads(zf.read("extension/package.json").decode("utf-8"))
        verify_manifest(pkg, "VSIX extension/package.json")

        notice_text = zf.read("extension/THIRD_PARTY_NOTICES.md").decode("utf-8")
        license_text = zf.read("extension/LICENSE.txt").decode("utf-8")
        if "MIT" not in notice_text or "Microsoft Corporation" not in notice_text or "1.148.0" not in notice_text:
            raise AssertionError("THIRD_PARTY_NOTICES.md must include MIT notice and VS Code 1.148.0 provenance")
        for required_phrase in (
            "Apache License",
            "Version 2.0, January 2004",
            "END OF TERMS AND CONDITIONS",
            "The MIT License (MIT)",
            "Copyright (c) Microsoft Corporation",
        ):
            if required_phrase not in license_text:
                raise AssertionError(f"LICENSE.txt missing required license text: {required_phrase}")

        for name in names:
            payload = zf.read(name).decode("utf-8", errors="ignore")
            if "/usr/share/code" in payload:
                raise AssertionError(f"Packaged file leaks local VS Code installation path: {name}")

        packaged_theme = None
        for theme_decl in pkg["contributes"]["themes"]:
            rel = theme_decl["path"]
            if rel.startswith("/") or ".." in Path(rel).parts:
                raise AssertionError(f"Theme path must stay inside extension/: {rel}")
            archive_theme_path = f"extension/{Path(rel).as_posix().lstrip('./')}"
            if archive_theme_path not in names:
                raise AssertionError(f"Declared theme file missing from VSIX: {archive_theme_path}")

            visited: set[str] = set()

            def validate_theme_includes(member_path: str) -> dict:
                if member_path in visited:
                    raise AssertionError(f"Cyclic theme include inside VSIX: {member_path}")
                visited.add(member_path)
                data = json.loads(zf.read(member_path).decode("utf-8"))
                include_rel = data.get("include")
                if include_rel is not None:
                    if not isinstance(include_rel, str) or include_rel.startswith("/"):
                        raise AssertionError(f"Theme include must be relative in-package path: {include_rel!r}")
                    parent_dir = Path(member_path).parent
                    target_norm = os.path.normpath((parent_dir / include_rel).as_posix())
                    if not target_norm.startswith("extension/"):
                        raise AssertionError(f"Theme include escapes extension/: {include_rel}")
                    if target_norm not in names:
                        raise AssertionError(f"Theme include target missing inside VSIX: {target_norm}")
                    validate_theme_includes(target_norm)
                return data

            packaged_theme = validate_theme_includes(archive_theme_path)

        assert packaged_theme is not None
        for key in ("semanticHighlighting", "tokenColors", "semanticTokenColors"):
            if packaged_theme.get(key) != expected_syntax[key]:
                raise AssertionError(f"Packaged theme syntax field modified: {key}")

        return packaged_theme


def run_checks(vscode_app: Path | None = None) -> dict:
    t_dir = theme_root_dir()
    r_root = find_repo_root(t_dir)
    artifacts = compile_theme(r_root, t_dir)

    disk_pkg = json.loads((t_dir / "extension" / "package.json").read_text(encoding="utf-8"))
    verify_manifest(disk_pkg, "extension/package.json")

    colors = artifacts.theme["colors"]
    resolved_tokens = artifacts.resolved_tokens

    # 1. Color format validity and key semantic invariants.
    for color_id, hex_value in colors.items():
        if not VALID_HEX_RE.match(hex_value):
            raise AssertionError(f"Invalid compiled color for {color_id}: {hex_value}")

    for forbidden in ("contrastBorder", "contrastActiveBorder"):
        if forbidden in colors:
            raise AssertionError(f"High-contrast color must not be overridden: {forbidden}")

    expected_mappings = {
        "editor.background": resolved_tokens["--stage-bg"],
        "editorGutter.background": resolved_tokens["--stage-bg"],
        "breadcrumb.background": resolved_tokens["--stage-bg"],
        "welcomePage.background": resolved_tokens["--stage-bg"],
        "terminal.background": resolved_tokens["--stage-bg"],
        "panel.background": resolved_tokens["--stage-bg"],
        "tab.activeBackground": resolved_tokens["--stage-bg"],
        "tab.unfocusedActiveBackground": resolved_tokens["--stage-bg"],
        "editorGroupHeader.tabsBackground": resolved_tokens["--surface"],
        "editorGroupHeader.connectedTabsBackground": resolved_tokens["--surface"],
        "surface.background": resolved_tokens["--surface-overlay"],
        "sideBar.background": resolved_tokens["--surface-overlay"],
        "activityBar.background": resolved_tokens["--surface-overlay"],
        "modernActivityBar.background": resolved_tokens["--surface-overlay"],
        "titleBar.activeBackground": resolved_tokens["--surface"],
        "statusBar.background": resolved_tokens["--bg"],
        "surface.border": resolved_tokens["--border"],
        "editor.border": resolved_tokens["--border"],
        "modernPanel.border": resolved_tokens["--border"],
        "modernSash.gripForeground": resolved_tokens["--border-hover"],
        "editorOverviewRuler.border": "#00000000",
        "input.background": resolved_tokens["--surface-raised"],
        "input.border": "#00000000",
        "focusBorder": resolved_tokens["--focus"],
        "list.activeSelectionBackground": resolved_tokens["--accent-soft"],
        "menu.selectionBackground": resolved_tokens["--accent-soft"],
        "tab.selectedBackground": resolved_tokens["--accent-soft"],
        "button.background": resolved_tokens["--accent"],
        "button.foreground": resolved_tokens["--fg-on-accent"],
        "editorError.foreground": resolved_tokens["--danger"],
        "editorWarning.foreground": resolved_tokens["--warning"],
    }
    for color_id, expected_hex in expected_mappings.items():
        actual_hex = colors.get(color_id)
        if actual_hex != expected_hex:
            raise AssertionError(
                f"Semantic mapping mismatch for {color_id}: expected {expected_hex}, got {actual_hex}"
            )

    # VS Code draws overview ruler marks below the thumb, so all thumb states need alpha.
    for state in ("background", "hoverBackground", "activeBackground"):
        color_id = f"scrollbarSlider.{state}"
        if not 0 < hex_to_rgba(colors[color_id])[3] < 1:
            raise AssertionError(f"{color_id} must be visible without covering overview ruler marks")

    # 2. Native VS Code color ID registry verification.
    snapshot_path = t_dir / "vendor" / "theme-defaults" / "vscode-color-ids.json"
    snapshot_ids = set(json.loads(snapshot_path.read_text(encoding="utf-8"))["colorIds"])
    unknown_in_snapshot = sorted(set(colors) - snapshot_ids)
    if unknown_in_snapshot:
        raise AssertionError(f"Unknown VS Code color IDs (not in 1.148.0 snapshot): {unknown_in_snapshot}")

    live_checked = False
    registry_source = f"snapshot (VS Code {SNAPSHOT_VSCODE_VERSION})"
    if vscode_app is not None:
        version, live_ids = extract_live_vscode_color_ids(vscode_app)
        unknown_in_live = sorted(set(colors) - live_ids)
        if unknown_in_live:
            raise AssertionError(f"Unknown VS Code color IDs (not in {vscode_app}): {unknown_in_live}")
        live_checked = True
        registry_source = f"live:{vscode_app} (VS Code {version})"

    # 3. Syntax integrity check against vendored Dark Modern / Dark+ / Dark VS chain.
    vendor_root = t_dir / "vendor" / "theme-defaults"
    expected_syntax = extract_upstream_syntax(vendor_root, "themes/dark_modern.json")
    for key in ("semanticHighlighting", "tokenColors", "semanticTokenColors"):
        if artifacts.theme.get(key) != expected_syntax[key]:
            raise AssertionError(f"Compiled theme modified upstream syntax field: {key}")

    # 4. Basic text & primary/key button contrast >= 4.5 (explicitly bounded scope).
    contrast_checks = [
        ("editor text on editor bg", colors["editor.foreground"], colors["editor.background"], None),
        ("workbench text on sidebar", colors["foreground"], colors["sideBar.background"], None),
        ("active tab text on active tab", colors["tab.activeForeground"], colors["tab.activeBackground"], None),
        ("inactive tab text on tab strip", colors["tab.inactiveForeground"], colors["tab.inactiveBackground"], None),
        ("input text on input bg", colors["input.foreground"], colors["input.background"], None),
        ("input placeholder on input bg", colors["input.placeholderForeground"], colors["input.background"], None),
        ("terminal text on terminal bg", colors["terminal.foreground"], colors["terminal.background"], None),
        ("primary button text on primary button", colors["button.foreground"], colors["button.background"], None),
        ("primary button text on hover button", colors["button.foreground"], colors["button.hoverBackground"], None),
        ("secondary button text on sidebar", colors["button.secondaryForeground"], colors["button.secondaryBackground"], colors["sideBar.background"]),
        ("secondary button text on editor", colors["button.secondaryForeground"], colors["button.secondaryBackground"], colors["editor.background"]),
        ("selected list row text on sidebar", colors["list.activeSelectionForeground"], colors["list.activeSelectionBackground"], colors["sideBar.background"]),
        ("selected menu item text on menu", colors["menu.selectionForeground"], colors["menu.selectionBackground"], colors["menu.background"]),
        ("remote status item text on badge", colors["statusBarItem.remoteForeground"], colors["statusBarItem.remoteBackground"], None),
    ]
    contrast_results: dict[str, float] = {}
    for label, fg_hex, bg_hex, backdrop_hex in contrast_checks:
        ratio = contrast_ratio(fg_hex, bg_hex, backdrop_hex)
        contrast_results[label] = round(ratio, 2)
        if ratio < CONTRAST_THRESHOLD:
            raise AssertionError(
                f"Contrast ratio below {CONTRAST_THRESHOLD}:1 for '{label}': {ratio:.2f}:1"
            )

    # 5. Reproducible build + VSIX structure + colorCustomizations validation.
    with tempfile.TemporaryDirectory(prefix="kk-vscode-theme-check-") as tmp:
        tmp_path = Path(tmp)
        out_a = build_to_output(tmp_path / "build-a")
        out_b = build_to_output(tmp_path / "build-b")

        if set(out_a.keys()) != set(out_b.keys()):
            raise AssertionError("Build artifact filenames differ across runs")

        for fname in sorted(out_a):
            if out_a[fname]["sha256"] != out_b[fname]["sha256"]:
                raise AssertionError(f"Build is not byte-for-byte reproducible for {fname}")

        vsix_path = Path(out_a[f"kk-studio-theme-preview-{EXPECTED_PREVIEW_VERSION}.vsix"]["path"])
        packaged_theme = verify_vsix_package(vsix_path, expected_syntax)

        standalone_theme = json.loads(
            Path(out_a["kk-studio-dark.json"]["path"]).read_text(encoding="utf-8")
        )
        if standalone_theme != packaged_theme:
            raise AssertionError("Standalone kk-studio-dark.json differs from VSIX packaged theme")

        customizations = json.loads(
            Path(out_a["workbench.colorCustomizations.json"]["path"]).read_text(encoding="utf-8")
        )
        if set(customizations.keys()) != {"workbench.colorCustomizations"}:
            raise AssertionError("workbench.colorCustomizations.json must only contain 'workbench.colorCustomizations'")
        if customizations["workbench.colorCustomizations"] != colors:
            raise AssertionError("workbench.colorCustomizations colors differ from compiled theme colors")

    return {
        "colorCount": len(colors),
        "tokenColorRules": len(expected_syntax["tokenColors"]),
        "semanticTokenColors": len(expected_syntax["semanticTokenColors"]),
        "registrySource": registry_source,
        "liveVscodeRegistryChecked": live_checked,
        "reproducibleSha256": {k: v["sha256"] for k, v in sorted(out_a.items())},
        "basicContrastRatios": contrast_results,
    }


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Validate KK Studio Dark VS Code theme source tokens, syntax integrity, native color IDs, VSIX structure, basic contrast, and build reproducibility."
    )
    parser.add_argument(
        "--vscode-app",
        type=Path,
        default=None,
        help=f"Optional path to local VS Code {EXPECTED_ENGINE} resources/app directory for live color registry verification.",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    try:
        summary = run_checks(vscode_app=args.vscode_app)
    except (AssertionError, ThemeCompileError, json.JSONDecodeError, KeyError, ET.ParseError) as exc:
        print(f"FAIL check: {exc}", file=sys.stderr)
        return 1
    print(json.dumps({"status": "PASS", **summary}, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
