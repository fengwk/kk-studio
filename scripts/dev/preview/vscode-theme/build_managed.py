#!/usr/bin/env python3
"""Stage the native KK Studio theme in a verified managed code-server runtime."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

sys.dont_write_bytecode = True

from theme_compiler import (
    ThemeCompileError,
    assemble_theme,
    compile_colors,
    extract_native_syntax,
    find_repo_root,
    format_json_bytes,
    theme_root_dir,
)

VSCODE = Path("lib/vscode")
DEFAULT_THEMES = VSCODE / "extensions/theme-defaults"
CONTRIBUTION = DEFAULT_THEMES / "package.json"
THEME_PATH = DEFAULT_THEMES / "themes/kk-studio-dark.json"
THEME_NAME = "KK Studio Dark"
THEME_CONTRIBUTION = {
    "id": THEME_NAME,
    "label": THEME_NAME,
    "uiTheme": "vs-dark",
    "path": "./themes/kk-studio-dark.json",
}


def read_json(path: Path) -> dict:
    return json.loads(path.read_bytes())


def derive_payload(runtime: Path, repo_root: Path) -> tuple[dict[Path, bytes], dict]:
    app = runtime / VSCODE
    vscode_version = read_json(app / "package.json")["version"]
    code_server_version = read_json(runtime / "package.json")["version"]
    manifest = read_json(runtime / CONTRIBUTION)
    themes = manifest["contributes"]["themes"]
    upstream, = (theme for theme in themes if theme.get("id") == "Dark Modern" and theme["uiTheme"] == "vs-dark")
    syntax = extract_native_syntax(runtime / DEFAULT_THEMES, upstream["path"])
    mapping, colors, _ = compile_colors(repo_root, theme_root_dir())
    if mapping["name"] != THEME_NAME:
        raise ThemeCompileError(f"Expected native theme name {THEME_NAME}")
    if (runtime / THEME_PATH).exists() or any(
        THEME_NAME in (theme.get("id"), theme.get("label")) for theme in themes
    ):
        raise ThemeCompileError(f"Native theme contribution already exists: {THEME_NAME}")

    themes.append(THEME_CONTRIBUTION)
    theme = assemble_theme(mapping, colors, syntax)
    payload = {
        CONTRIBUTION: format_json_bytes(manifest),
        THEME_PATH: format_json_bytes(theme),
    }
    evidence = {
        "codeServerVersion": code_server_version,
        "vscodeVersion": vscode_version,
        "themeName": THEME_NAME,
        "contribution": THEME_CONTRIBUTION,
        "mappedColors": len(colors),
        "syntaxEntry": upstream["path"],
        "syntaxSha256": hashlib.sha256(format_json_bytes(syntax)).hexdigest(),
        "tokenColorRules": len(syntax["tokenColors"]),
        "semanticTokenColors": len(syntax["semanticTokenColors"]),
        "stagedFiles": {
            path.as_posix(): hashlib.sha256(data).hexdigest() for path, data in payload.items()
        },
    }
    return payload, evidence


def apply_staged_runtime(runtime: Path) -> dict:
    if not runtime.is_dir():
        raise ThemeCompileError(f"Staged code-server runtime is not a directory: {runtime}")
    # Resolve and validate every input before writing; release staging is discarded on write failure.
    payload, evidence = derive_payload(runtime, find_repo_root())
    for path, data in payload.items():
        with (runtime / path).open("xb" if path == THEME_PATH else "wb") as stream:
            stream.write(data)
    return evidence


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--staged-runtime",
        required=True,
        type=Path,
        help="Disposable code-server directory extracted from a SHA-256-verified release asset",
    )
    args = parser.parse_args()
    try:
        evidence = apply_staged_runtime(args.staged_runtime)
        print(format_json_bytes(evidence).decode(), end="")
    except (OSError, ThemeCompileError, KeyError, TypeError, ValueError) as exc:
        parser.exit(1, f"Managed theme staging failed: {exc}\n")


if __name__ == "__main__":
    main()
