#!/usr/bin/env python3
"""Offline builder for KK Studio Dark VS Code theme preview artifacts."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

sys.dont_write_bytecode = True

from theme_compiler import (
    ThemeCompileError,
    compile_theme,
    format_json_bytes,
    write_reproducible_vsix,
)


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Build reproducible KK Studio Dark VS Code preview artifacts (.vsix, theme JSON, workbench.colorCustomizations JSON)."
    )
    parser.add_argument(
        "--output",
        required=True,
        help="Absolute output directory where build artifacts will be written.",
    )
    return parser.parse_args(argv)


def build_to_output(output_dir: Path) -> dict[str, dict[str, str]]:
    if not output_dir.is_absolute():
        raise ThemeCompileError(f"--output must be an absolute path, got: {output_dir}")

    output_dir.mkdir(parents=True, exist_ok=True)
    artifacts = compile_theme()
    pkg = artifacts.package_manifest
    vsix_name = f"{pkg['name']}-{pkg['version']}.vsix"

    vsix_path = output_dir / vsix_name
    theme_path = output_dir / "kk-studio-dark.json"
    customizations_path = output_dir / "workbench.colorCustomizations.json"

    write_reproducible_vsix(vsix_path, artifacts.vsix_entries)
    theme_bytes = format_json_bytes(artifacts.theme)
    customizations_bytes = format_json_bytes(artifacts.color_customizations)
    theme_path.write_bytes(theme_bytes)
    customizations_path.write_bytes(customizations_bytes)

    results = {}
    for artifact_path in (vsix_path, theme_path, customizations_path):
        results[artifact_path.name] = {
            "path": str(artifact_path),
            "sha256": hashlib.sha256(artifact_path.read_bytes()).hexdigest(),
            "bytes": str(artifact_path.stat().st_size),
        }
    return results


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    try:
        results = build_to_output(Path(args.output))
    except ThemeCompileError as exc:
        print(f"build failed: {exc}", file=sys.stderr)
        return 1
    print(json.dumps({"output": args.output, "artifacts": results}, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
