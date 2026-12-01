#!/usr/bin/env python3
"""Build a local derivative of the pinned managed Linux AMD64 runtime."""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import re
import sys
import tarfile
import tempfile
from pathlib import Path
from typing import BinaryIO

sys.dont_write_bytecode = True

from managed_startup import WORKBENCH, apply_managed_startup
from theme_compiler import (
    ThemeCompileError,
    assemble_theme,
    compile_colors,
    extract_native_syntax,
    find_repo_root,
    format_json_bytes,
    theme_root_dir,
)

RUNTIME_VERSION = "4.146.0-kk.1"
VSCODE_VERSION = "1.146.0"
PLATFORM = "linux-amd64"
ARCHIVE_ROOT = f"code-server-{RUNTIME_VERSION}-{PLATFORM}"
DERIVED_ARCHIVE = f"{ARCHIVE_ROOT}-kk-theme-local.tar.gz"
VSCODE = Path("lib/vscode")
DEFAULT_THEMES = VSCODE / "extensions/theme-defaults"
CONTRIBUTION = DEFAULT_THEMES / "package.json"
THEME_PATH = DEFAULT_THEMES / "themes/kk-studio-dark.json"


def read_json(path: Path) -> dict:
    return json.loads(path.read_bytes())


def file_sha256(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def registered_color_ids(app: Path) -> set[str]:
    # This symbol belongs to the pinned 1.146 web bundle, not the desktop preview bundle.
    js = (app / WORKBENCH).read_text(encoding="utf-8")
    if "function de(s,o,e,t,i){return pbt.registerColor(s,o,e,t,i)}" not in js:
        raise ThemeCompileError("Pinned 1.146 web color registry helper not found")
    ids = set(re.findall(r'\bde\("([^"]+)"', js))
    for path in (app / "extensions").glob("*/package.json"):
        ids.update(color["id"] for color in read_json(path).get("contributes", {}).get("colors", []))
    return ids


def derive_payload(runtime: Path, repo_root: Path) -> tuple[dict[Path, bytes], dict]:
    app = runtime / VSCODE
    if read_json(app / "package.json")["version"] != VSCODE_VERSION:
        raise ThemeCompileError(f"Expected VS Code {VSCODE_VERSION}")
    manifest = read_json(runtime / CONTRIBUTION)
    themes = manifest["contributes"]["themes"]
    upstream, = (t for t in themes if t.get("id") == "Dark Modern" and t["uiTheme"] == "vs-dark")
    syntax = extract_native_syntax(runtime / DEFAULT_THEMES, upstream["path"])
    mapping, colors, _ = compile_colors(repo_root, theme_root_dir())
    registry = registered_color_ids(app)
    unknown = sorted(colors.keys() - registry)
    if unknown:
        raise ThemeCompileError(f"Unregistered 1.146 workbench colors: {', '.join(unknown)}")

    name = mapping["name"]
    if (runtime / THEME_PATH).exists() or any(name in (t.get("id"), t["label"]) for t in themes):
        raise ThemeCompileError(f"Native theme contribution already exists: {name}")
    themes.append({"id": name, "label": name, "uiTheme": "vs-dark", "path": "./themes/kk-studio-dark.json"})
    theme = assemble_theme(mapping, colors, syntax)
    payload = {
        CONTRIBUTION: format_json_bytes(manifest),
        THEME_PATH: format_json_bytes(theme),
        **{VSCODE / path: data for path, data in apply_managed_startup(app, theme).items()},
    }
    evidence = {
        "vscodeVersion": VSCODE_VERSION,
        "inputWorkbenchSha256": file_sha256(app / WORKBENCH),
        "registryIds": len(registry),
        "mappedColors": len(colors),
        "syntaxEntry": upstream["path"],
        "syntaxSha256": hashlib.sha256(format_json_bytes(syntax)).hexdigest(),
        "tokenColorRules": len(syntax["tokenColors"]),
        "semanticTokenColors": len(syntax["semanticTokenColors"]),
        "payloadSha256": {path.as_posix(): hashlib.sha256(data).hexdigest() for path, data in payload.items()},
    }
    return payload, evidence


def write_derivative(source: BinaryIO, destination: Path, payload: dict[Path, bytes]) -> None:
    pending = {f"{ARCHIVE_ROOT}/{path.as_posix()}": data for path, data in payload.items()}
    theme_path = f"{ARCHIVE_ROOT}/{THEME_PATH.as_posix()}"
    with (
        tarfile.open(fileobj=source, mode="r|gz") as original,
        destination.open("xb") as output,
        gzip.GzipFile(filename="", fileobj=output, mode="wb", compresslevel=6, mtime=0) as compressed,
        tarfile.open(fileobj=compressed, mode="w|") as derived,
    ):
        # Preserve the verified input order, metadata and symlinks outside the payload.
        for member in original:
            data = pending.pop(member.name, None)
            if data is not None:
                member.size = len(data)
                derived.addfile(member, io.BytesIO(data))
            else:
                derived.addfile(member, original.extractfile(member) if member.isfile() else None)
        if pending.keys() != {theme_path}:
            raise ThemeCompileError("Pinned archive must contain every patch target and no KK theme")
        data = pending[theme_path]
        member = tarfile.TarInfo(theme_path)
        member.size = len(data)
        derived.addfile(member, io.BytesIO(data))


def build_managed(source: Path, output: Path) -> dict:
    if not output.is_absolute() or output.exists():
        raise ThemeCompileError("--output must be a new absolute directory in a temporary root")
    repo_root = find_repo_root()
    manifest = read_json(repo_root / "daemon/runtime-manifest.json")
    if manifest["codeServerVersion"] != RUNTIME_VERSION:
        raise ThemeCompileError(f"Expected managed code-server version {RUNTIME_VERSION}")
    asset = manifest["codeServer"][PLATFORM]
    with source.open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
        if actual != asset["sha256"]:
            raise ThemeCompileError(f"Managed runtime SHA-256 mismatch: expected {asset['sha256']}, got {actual}")
        stream.seek(0)
        with tempfile.TemporaryDirectory(prefix="kk-managed-theme-", dir=output.parent) as tmp:
            with tarfile.open(fileobj=stream, mode="r:gz") as archive:
                archive.extractall(tmp, filter="data")
            payload, evidence = derive_payload(Path(tmp) / ARCHIVE_ROOT, repo_root)
        stream.seek(0)
        output.mkdir()
        derived = output / DERIVED_ARCHIVE
        write_derivative(stream, derived, payload)
    evidence = {
        "input": asset,
        "output": {"name": derived.name, "sha256": file_sha256(derived)},
        **evidence,
    }
    (output / "build-evidence.json").write_bytes(format_json_bytes(evidence))
    return evidence


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", required=True, type=Path, help="Official linux-amd64 tar.gz from the runtime manifest")
    parser.add_argument("--output", required=True, type=Path, help="New absolute directory inside an existing temporary root")
    args = parser.parse_args()
    try:
        print(format_json_bytes(build_managed(args.archive, args.output)).decode(), end="")
    except (OSError, ThemeCompileError, tarfile.TarError) as exc:
        parser.exit(1, f"Managed theme build failed: {exc}\n")


if __name__ == "__main__":
    main()
