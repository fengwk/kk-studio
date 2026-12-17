#!/usr/bin/env python3
"""Offline compiler and VSIX packager helpers for the KK Studio Dark VS Code theme."""

from __future__ import annotations

import hashlib
import json
import re
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any
import xml.etree.ElementTree as ET


VSIX_FIXED_DATE_TIME = (2026, 1, 1, 0, 0, 0)
VALID_HEX_RE = re.compile(r"^#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
RAW_HEX_RE = re.compile(r"#[0-9a-fA-F]{3,8}\b")
VAR_TOKEN_RE = re.compile(r"--[a-zA-Z0-9_-]+")
CSS_COMMENT_RE = re.compile(r"/\*.*?\*/", re.DOTALL)
CSS_DECL_RE = re.compile(r"(--[a-zA-Z0-9_-]+)\s*:\s*([^;]+);")
HEX_ANY_RE = re.compile(r"^#([0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")


class ThemeCompileError(ValueError):
    """Raised when CSS token parsing, resolution, syntax extraction, or packaging fails."""


@dataclass(frozen=True)
class CompiledArtifacts:
    theme: dict[str, Any]
    color_customizations: dict[str, Any]
    resolved_tokens: dict[str, str]
    package_manifest: dict[str, Any]
    vsix_entries: dict[str, bytes]


def theme_root_dir() -> Path:
    return Path(__file__).resolve().parent


def find_repo_root(start: Path | None = None) -> Path:
    anchor = (start or theme_root_dir()).resolve()
    for candidate in (anchor, *anchor.parents):
        if (candidate / "client" / "web" / "src" / "styles.css").is_file():
            return candidate
    raise ThemeCompileError("Cannot locate repository root containing client/web/src/styles.css")


def extract_root_block(css_text: str) -> str:
    cleaned = CSS_COMMENT_RE.sub("", css_text)
    match = re.search(r":root\s*\{", cleaned)
    if not match:
        raise ThemeCompileError("Missing :root block in client/web/src/styles.css")
    start = match.end()
    depth = 1
    idx = start
    while idx < len(cleaned) and depth > 0:
        ch = cleaned[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return cleaned[start:idx]
        idx += 1
    raise ThemeCompileError("Unterminated :root block in client/web/src/styles.css")


def parse_css_root_tokens(css_path: Path) -> dict[str, str]:
    css_text = css_path.read_text(encoding="utf-8")
    root_block = extract_root_block(css_text)
    tokens: dict[str, str] = {}
    for match in CSS_DECL_RE.finditer(root_block):
        name = match.group(1).strip()
        value = match.group(2).strip()
        if name in tokens:
            raise ThemeCompileError(f"Duplicate CSS custom property in :root: {name}")
        tokens[name] = value
    if not tokens:
        raise ThemeCompileError("No CSS custom properties found in :root")
    return tokens


def split_top_level_args(text: str) -> list[str]:
    parts: list[str] = []
    depth = 0
    start = 0
    for idx, ch in enumerate(text):
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth < 0:
                raise ThemeCompileError(f"Unbalanced parentheses in CSS expression: {text}")
        elif ch == "," and depth == 0:
            parts.append(text[start:idx].strip())
            start = idx + 1
    if depth != 0:
        raise ThemeCompileError(f"Unbalanced parentheses in CSS expression: {text}")
    parts.append(text[start:].strip())
    return parts


def parse_hex_color(value: str) -> tuple[float, float, float, float]:
    match = HEX_ANY_RE.match(value)
    if not match:
        raise ThemeCompileError(f"Invalid hex color literal: {value}")
    digits = match.group(1)
    if len(digits) in (3, 4):
        digits = "".join(ch * 2 for ch in digits)
    r = int(digits[0:2], 16) / 255.0
    g = int(digits[2:4], 16) / 255.0
    b = int(digits[4:6], 16) / 255.0
    a = int(digits[6:8], 16) / 255.0 if len(digits) == 8 else 1.0
    return (r, g, b, a)


def parse_mix_component(component: str) -> tuple[str, float | None]:
    # Support CSS Color 4 "<color> <pct>%" or "<pct>% <color>" at top level.
    comp = component.strip()
    if not comp:
        raise ThemeCompileError("Empty color-mix() component")

    # Tokenize by top-level whitespace.
    pieces: list[str] = []
    depth = 0
    start = 0
    in_space = False
    for idx, ch in enumerate(comp):
        if ch == "(":
            depth += 1
            in_space = False
        elif ch == ")":
            depth -= 1
            in_space = False
        elif ch.isspace() and depth == 0:
            if not in_space and idx > start:
                pieces.append(comp[start:idx])
                in_space = True
            start = idx + 1
        else:
            if in_space:
                start = idx
                in_space = False
    if start < len(comp) and not comp[start:].isspace():
        pieces.append(comp[start:].strip())

    if len(pieces) == 1:
        return (pieces[0], None)
    if len(pieces) == 2:
        if pieces[1].endswith("%"):
            return (pieces[0], float(pieces[1][:-1]))
        if pieces[0].endswith("%"):
            return (pieces[1], float(pieces[0][:-1]))
    raise ThemeCompileError(f"Unsupported color-mix() component syntax: {component}")


def evaluate_color_mix(
    expr: str,
    raw_tokens: dict[str, str],
    stack: tuple[str, ...],
) -> tuple[float, float, float, float]:
    inner = expr[len("color-mix(") : -1].strip()
    args = split_top_level_args(inner)
    if len(args) != 3:
        raise ThemeCompileError(f"Expected 3 arguments in color-mix(): {expr}")
    colorspace = " ".join(args[0].lower().split())
    if colorspace != "in srgb":
        raise ThemeCompileError(f"Only 'in srgb' is supported in color-mix(): {expr}")

    c1_expr, p1 = parse_mix_component(args[1])
    c2_expr, p2 = parse_mix_component(args[2])

    if p1 is None and p2 is None:
        p1, p2 = 50.0, 50.0
    elif p1 is not None and p2 is None:
        p2 = 100.0 - p1
    elif p1 is None and p2 is not None:
        p1 = 100.0 - p2

    assert p1 is not None and p2 is not None
    if p1 < 0 or p2 < 0:
        raise ThemeCompileError(f"Negative percentages are invalid in color-mix(): {expr}")
    total = p1 + p2
    if total <= 0:
        raise ThemeCompileError(f"Percentages must sum to > 0 in color-mix(): {expr}")

    alpha_multiplier = total / 100.0 if total < 100.0 else 1.0
    w1 = p1 / total
    w2 = p2 / total

    r1, g1, b1, a1 = resolve_color_expr(c1_expr, raw_tokens, stack)
    r2, g2, b2, a2 = resolve_color_expr(c2_expr, raw_tokens, stack)

    a_interp = w1 * a1 + w2 * a2
    if a_interp <= 0.0:
        return (0.0, 0.0, 0.0, 0.0)

    r_interp = (w1 * r1 * a1 + w2 * r2 * a2) / a_interp
    g_interp = (w1 * g1 * a1 + w2 * g2 * a2) / a_interp
    b_interp = (w1 * b1 * a1 + w2 * b2 * a2) / a_interp
    a_final = min(1.0, max(0.0, a_interp * alpha_multiplier))
    return (
        min(1.0, max(0.0, r_interp)),
        min(1.0, max(0.0, g_interp)),
        min(1.0, max(0.0, b_interp)),
        a_final,
    )


def resolve_color_expr(
    expr: str,
    raw_tokens: dict[str, str],
    stack: tuple[str, ...] = (),
) -> tuple[float, float, float, float]:
    value = expr.strip()
    if value.lower() == "transparent":
        return (0.0, 0.0, 0.0, 0.0)
    if value.startswith("#"):
        return parse_hex_color(value)
    if value.startswith("var(") and value.endswith(")"):
        inner = value[4:-1].strip()
        args = split_top_level_args(inner)
        if not args or not args[0].startswith("--"):
            raise ThemeCompileError(f"Invalid var() expression: {expr}")
        token_name = args[0]
        if token_name in stack:
            cycle = " -> ".join((*stack, token_name))
            raise ThemeCompileError(f"Cyclic CSS token reference: {cycle}")
        if token_name in raw_tokens:
            return resolve_color_expr(raw_tokens[token_name], raw_tokens, (*stack, token_name))
        if len(args) == 2:
            return resolve_color_expr(args[1], raw_tokens, (*stack, token_name))
        raise ThemeCompileError(f"Undefined CSS token referenced: {token_name}")
    if value.startswith("color-mix(") and value.endswith(")"):
        return evaluate_color_mix(value, raw_tokens, stack)
    raise ThemeCompileError(f"Unsupported CSS color expression: {expr}")


def rgba_to_hex(rgba: tuple[float, float, float, float]) -> str:
    r = max(0, min(255, round(rgba[0] * 255)))
    g = max(0, min(255, round(rgba[1] * 255)))
    b = max(0, min(255, round(rgba[2] * 255)))
    a = max(0, min(255, round(rgba[3] * 255)))
    if a == 255:
        return f"#{r:02x}{g:02x}{b:02x}"
    return f"#{r:02x}{g:02x}{b:02x}{a:02x}"


def validate_mapping_sources(mapping: dict[str, Any], css_tokens: dict[str, str]) -> None:
    colors = mapping.get("colors")
    if not isinstance(colors, dict) or not colors:
        raise ThemeCompileError("Theme mapping must contain a non-empty 'colors' object")
    for color_id, expr in colors.items():
        if not isinstance(color_id, str) or not color_id.strip():
            raise ThemeCompileError(f"Invalid VS Code color id: {color_id!r}")
        if not isinstance(expr, str) or not expr.strip():
            raise ThemeCompileError(f"Invalid color expression for {color_id}: {expr!r}")
        if RAW_HEX_RE.search(expr):
            raise ThemeCompileError(
                f"Mapping for {color_id} must not hardcode hex literals ({expr})"
            )
        for token_name in VAR_TOKEN_RE.findall(expr):
            if token_name.startswith("--palette-"):
                raise ThemeCompileError(
                    f"Mapping for {color_id} must use semantic tokens, not {token_name}"
                )
            if token_name not in css_tokens:
                raise ThemeCompileError(
                    f"Mapping for {color_id} references unknown CSS token {token_name}"
                )


def verify_vendor_provenance(vendor_root: Path) -> dict[str, Any]:
    provenance_path = vendor_root / "PROVENANCE.json"
    if not provenance_path.is_file():
        raise ThemeCompileError(f"Missing vendor provenance file: {provenance_path}")
    provenance = json.loads(provenance_path.read_text(encoding="utf-8"))
    files = provenance.get("files")
    if not isinstance(files, dict) or not files:
        raise ThemeCompileError("PROVENANCE.json must declare non-empty 'files'")
    for rel_path, meta in files.items():
        target = (vendor_root / rel_path).resolve()
        if not target.is_relative_to(vendor_root.resolve()) or not target.is_file():
            raise ThemeCompileError(f"Missing vendored upstream theme file: {rel_path}")
        actual_sha = hashlib.sha256(target.read_bytes()).hexdigest()
        expected_sha = meta.get("sha256")
        if actual_sha != expected_sha:
            raise ThemeCompileError(
                f"Vendor file SHA-256 mismatch for {rel_path}: expected {expected_sha}, got {actual_sha}"
            )
    return provenance


def extract_upstream_syntax(vendor_root: Path, entry_rel_path: str) -> dict[str, Any]:
    verify_vendor_provenance(vendor_root)
    return extract_native_syntax(vendor_root, entry_rel_path)


def extract_native_syntax(syntax_root: Path, entry_rel_path: str) -> dict[str, Any]:
    vendor_resolved = syntax_root.resolve()

    chain: list[dict[str, Any]] = []
    visited: set[Path] = set()

    def load_chain(theme_file: Path) -> None:
        resolved = theme_file.resolve()
        if not resolved.is_relative_to(vendor_resolved):
            raise ThemeCompileError(f"Upstream include escapes vendor root: {theme_file}")
        if resolved in visited:
            raise ThemeCompileError(f"Cyclic upstream include: {resolved}")
        if not resolved.is_file():
            raise ThemeCompileError(f"Missing upstream theme file: {resolved}")
        visited.add(resolved)
        data = json.loads(resolved.read_text(encoding="utf-8"))
        include_rel = data.get("include")
        if include_rel:
            if not isinstance(include_rel, str):
                raise ThemeCompileError(f"Invalid include in {resolved}")
            load_chain(resolved.parent / include_rel)
        chain.append(data)

    load_chain(vendor_resolved / entry_rel_path)

    semantic_highlighting = False
    token_colors: list[Any] = []
    semantic_token_colors: dict[str, Any] = {}

    for layer in chain:
        if layer.get("semanticHighlighting") is True:
            semantic_highlighting = True
        layer_tokens = layer.get("tokenColors")
        if isinstance(layer_tokens, list):
            token_colors.extend(layer_tokens)
        layer_semantic = layer.get("semanticTokenColors")
        if isinstance(layer_semantic, dict):
            semantic_token_colors.update(layer_semantic)

    if not token_colors:
        raise ThemeCompileError("Extracted upstream tokenColors must not be empty")
    if not semantic_token_colors:
        raise ThemeCompileError("Extracted upstream semanticTokenColors must not be empty")

    return {
        "semanticHighlighting": semantic_highlighting,
        "tokenColors": token_colors,
        "semanticTokenColors": semantic_token_colors,
    }


def format_json_bytes(data: Any) -> bytes:
    return (json.dumps(data, indent=2, ensure_ascii=False) + "\n").encode("utf-8")


def build_content_types_xml(archive_paths: list[str]) -> bytes:
    extensions = sorted({Path(p).suffix.lstrip(".").lower() for p in archive_paths if Path(p).suffix})
    default_content_types = {
        "json": "application/json",
        "vsixmanifest": "text/xml",
        "md": "text/markdown",
        "txt": "text/plain",
    }
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">',
    ]
    for ext in extensions:
        content_type = default_content_types.get(ext)
        if not content_type:
            raise ThemeCompileError(f"No OPC content type configured for .{ext}")
        lines.append(f'  <Default Extension="{ext}" ContentType="{content_type}" />')
    lines.append("</Types>")
    return ("\n".join(lines) + "\n").encode("utf-8")


def build_vsix_manifest_xml(pkg: dict[str, Any]) -> bytes:
    root = ET.Element(
        "PackageManifest",
        {
            "Version": "2.0.0",
            "xmlns": "http://schemas.microsoft.com/developer/vsx-schema/2011",
            "xmlns:d": "http://schemas.microsoft.com/developer/vsx-schema-design/2011",
        },
    )
    metadata = ET.SubElement(root, "Metadata")
    ET.SubElement(
        metadata,
        "Identity",
        {
            "Language": "en-US",
            "Id": str(pkg["name"]),
            "Version": str(pkg["version"]),
            "Publisher": str(pkg["publisher"]),
        },
    )
    ET.SubElement(metadata, "DisplayName").text = str(pkg["displayName"])
    desc = ET.SubElement(metadata, "Description", {"xml:space": "preserve"})
    desc.text = str(pkg["description"])
    ET.SubElement(metadata, "Tags").text = "theme,dark,color-theme"
    ET.SubElement(metadata, "Categories").text = ",".join(pkg.get("categories", ["Themes"]))
    props = ET.SubElement(metadata, "Properties")
    ET.SubElement(
        props,
        "Property",
        {
            "Id": "Microsoft.VisualStudio.Code.Engine",
            "Value": str(pkg["engines"]["vscode"]),
        },
    )
    ET.SubElement(
        props,
        "Property",
        {"Id": "Microsoft.VisualStudio.Code.ExtensionDependencies", "Value": ""},
    )
    ET.SubElement(
        props,
        "Property",
        {"Id": "Microsoft.VisualStudio.Code.ExtensionPack", "Value": ""},
    )
    ET.SubElement(
        props,
        "Property",
        {"Id": "Microsoft.VisualStudio.Code.ExtensionKind", "Value": "ui,workspace"},
    )
    ET.SubElement(metadata, "License").text = "extension/LICENSE.txt"

    installation = ET.SubElement(root, "Installation")
    ET.SubElement(installation, "InstallationTarget", {"Id": "Microsoft.VisualStudio.Code"})
    ET.SubElement(root, "Dependencies")

    assets = ET.SubElement(root, "Assets")
    ET.SubElement(
        assets,
        "Asset",
        {
            "Type": "Microsoft.VisualStudio.Code.Manifest",
            "Path": "extension/package.json",
            "Addressable": "true",
        },
    )
    ET.SubElement(
        assets,
        "Asset",
        {
            "Type": "Microsoft.VisualStudio.Services.Content.Details",
            "Path": "extension/README.md",
            "Addressable": "true",
        },
    )
    ET.SubElement(
        assets,
        "Asset",
        {
            "Type": "Microsoft.VisualStudio.Services.Content.License",
            "Path": "extension/LICENSE.txt",
            "Addressable": "true",
        },
    )

    ET.indent(root, space="  ")
    xml_bytes = ET.tostring(root, encoding="utf-8", xml_declaration=False)
    return b'<?xml version="1.0" encoding="utf-8"?>\n' + xml_bytes + b"\n"


def compile_colors(repo_root: Path, theme_dir: Path) -> tuple[dict, dict[str, str], dict[str, str]]:
    mapping_path = theme_dir / "src" / "kk-studio-dark.tokens.json"
    mapping = json.loads(mapping_path.read_text(encoding="utf-8"))

    css_rel = mapping.get("sourceCss")
    if not isinstance(css_rel, str):
        raise ThemeCompileError("Theme mapping missing 'sourceCss'")
    css_path = (repo_root / css_rel).resolve()
    if not css_path.is_relative_to(repo_root) or not css_path.is_file():
        raise ThemeCompileError(f"Invalid sourceCss path: {css_rel}")

    css_tokens = parse_css_root_tokens(css_path)
    validate_mapping_sources(mapping, css_tokens)

    referenced_tokens: set[str] = set()
    for expr in mapping["colors"].values():
        referenced_tokens.update(VAR_TOKEN_RE.findall(expr))

    resolved_css_colors: dict[str, str] = {}
    for token_name in sorted(referenced_tokens):
        if token_name not in css_tokens:
            raise ThemeCompileError(f"Referenced CSS token not defined in :root: {token_name}")
        resolved_token_hex = rgba_to_hex(resolve_color_expr(css_tokens[token_name], css_tokens))
        if not VALID_HEX_RE.match(resolved_token_hex):
            raise ThemeCompileError(
                f"Resolved color for {token_name} is invalid: {resolved_token_hex}"
            )
        resolved_css_colors[token_name] = resolved_token_hex

    compiled_colors: dict[str, str] = {}
    for color_id, expr in mapping["colors"].items():
        resolved_hex = rgba_to_hex(resolve_color_expr(expr, css_tokens))
        if not VALID_HEX_RE.match(resolved_hex):
            raise ThemeCompileError(f"Resolved color for {color_id} is invalid: {resolved_hex}")
        compiled_colors[color_id] = resolved_hex

    return mapping, compiled_colors, resolved_css_colors


def assemble_theme(mapping: dict, colors: dict[str, str], syntax: dict) -> dict:
    return {
        "$schema": "vscode://schemas/color-theme",
        "name": mapping["name"],
        "type": mapping["type"],
        "semanticHighlighting": syntax["semanticHighlighting"],
        "colors": colors,
        "tokenColors": syntax["tokenColors"],
        "semanticTokenColors": syntax["semanticTokenColors"],
    }


def compile_theme(
    repo_root: Path | None = None,
    theme_dir: Path | None = None,
) -> CompiledArtifacts:
    resolved_theme_dir = (theme_dir or theme_root_dir()).resolve()
    resolved_repo_root = (repo_root or find_repo_root(resolved_theme_dir)).resolve()
    mapping, compiled_colors, resolved_css_colors = compile_colors(resolved_repo_root, resolved_theme_dir)

    syntax_rel = mapping.get("syntaxSource")
    if not isinstance(syntax_rel, str):
        raise ThemeCompileError("Theme mapping missing 'syntaxSource'")
    syntax_path = (resolved_theme_dir / syntax_rel).resolve()
    vendor_root = (resolved_theme_dir / "vendor" / "theme-defaults").resolve()
    if not syntax_path.is_relative_to(vendor_root):
        raise ThemeCompileError(f"syntaxSource must reside inside vendor/theme-defaults: {syntax_rel}")
    syntax_entry = str(syntax_path.relative_to(vendor_root).as_posix())
    syntax = extract_upstream_syntax(vendor_root, syntax_entry)

    theme_json = assemble_theme(mapping, compiled_colors, syntax)
    color_customizations_json = {
        "workbench.colorCustomizations": compiled_colors,
    }

    ext_dir = resolved_theme_dir / "extension"
    package_manifest = json.loads((ext_dir / "package.json").read_text(encoding="utf-8"))

    theme_rel_in_ext = package_manifest["contributes"]["themes"][0]["path"]
    norm_theme_rel = Path(theme_rel_in_ext).as_posix().lstrip("./")

    entries: dict[str, bytes] = {
        "extension/package.json": (ext_dir / "package.json").read_bytes(),
        "extension/README.md": (ext_dir / "README.md").read_bytes(),
        "extension/LICENSE.txt": (ext_dir / "LICENSE.txt").read_bytes(),
        "extension/THIRD_PARTY_NOTICES.md": (ext_dir / "THIRD_PARTY_NOTICES.md").read_bytes(),
        f"extension/{norm_theme_rel}": format_json_bytes(theme_json),
        "extension.vsixmanifest": build_vsix_manifest_xml(package_manifest),
    }
    entries["[Content_Types].xml"] = build_content_types_xml(list(entries.keys()))

    return CompiledArtifacts(
        theme=theme_json,
        color_customizations=color_customizations_json,
        resolved_tokens=resolved_css_colors,
        package_manifest=package_manifest,
        vsix_entries=entries,
    )


def write_reproducible_vsix(vsix_path: Path, entries: dict[str, bytes]) -> None:
    with zipfile.ZipFile(
        vsix_path,
        mode="w",
        compression=zipfile.ZIP_DEFLATED,
        compresslevel=9,
    ) as zf:
        for archive_path in sorted(entries):
            info = zipfile.ZipInfo(filename=archive_path, date_time=VSIX_FIXED_DATE_TIME)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            zf.writestr(info, entries[archive_path])
