"""Native startup palette seams in the checksum-pinned VS Code 1.146 web runtime."""

import json
import re
from pathlib import Path

from theme_compiler import ThemeCompileError

SERVER_MAIN = Path("out/server-main.js")
WORKBENCH_HTML = Path("out/vs/code/browser/workbench/workbench.html")
WORKBENCH = WORKBENCH_HTML.with_suffix(".js")
READY_MESSAGE_TYPE = "kk-studio.ide.workbench-ready"

# Keys of managedInitialColorThemeColors in v4.146.0-kk.3:patches/managed-workbench.diff.
STARTUP_COLOR_IDS = (
    "editor.background",
    "editor.foreground",
    "editorGroupHeader.tabsBackground",
    "editorGroupHeader.connectedTabsBackground",
    "sideBar.background",
    "sideBar.foreground",
    "statusBar.background",
    "statusBar.foreground",
)


def replace_once(text: str, anchor: str, replacement: str) -> str:
    if text.count(anchor) != 1:
        raise ThemeCompileError(f"Pinned native seam must occur exactly once: {anchor}")
    return text.replace(anchor, replacement, 1)


def emit_workbench_ready(workbench: str) -> str:
    # Workbench.startup(): first render + grid layout have returned, and restore has begun.
    # The native editor-groups promise is independent of extension activation and iframe load.
    startup = "this.renderWorkbench(e,u,n,r),this.createWorkbenchLayout(),this.layout(),this.restore(i)"
    return replace_once(
        workbench, startup,
        startup + ';const kkView=t.get(It).studioManagedView;'
        'if(kkView&&typeof kkView.bindingEpoch==="string"&&/^[1-9][0-9]*$/.test(kkView.bindingEpoch)'
        '&&window.parent!==window){void this.editorGroupService.whenReady.then(()=>{'
        f'window.parent.postMessage({{type:"{READY_MESSAGE_TYPE}",viewId:kkView.viewId,'
        'bindingEpoch:kkView.bindingEpoch},window.location.origin)})}',
    )


def apply_managed_startup(app: Path, theme: dict) -> dict[Path, bytes]:
    palette = {key: theme["colors"][key] for key in STARTUP_COLOR_IDS}
    if not re.fullmatch(r"#[0-9a-f]{6}", palette["editor.background"]):
        raise ThemeCompileError("The managed startup background must be opaque")

    server = (app / SERVER_MAIN).read_text(encoding="utf-8")
    # _handleRoot starts with the validated managed-route flag and its private relative base.
    original = re.search(r'\btse=(\{"editor\.background":[^}]+\})(?=,nse=)', server)
    if original is None or tuple(json.loads(original[1])) != STARTUP_COLOR_IDS:
        raise ThemeCompileError("Pinned managed WebClientServer palette not found")
    server = replace_once(server, original[1], json.dumps(palette, separators=(",", ":")))
    server = replace_once(
        server, 'configurationDefaults:i?{"workbench.colorTheme":"Dark Modern"}:void 0',
        'configurationDefaults:i?{"workbench.colorTheme":' + json.dumps(theme["name"]) + '}:void 0',
    )
    # Only managed responses get a rule; it stops matching at native renderWorkbench().
    server = replace_once(
        server, "WORKBENCH_WEB_CONFIGURATION:h(oe),WORKBENCH_AUTH_SESSION:",
        'WORKBENCH_MANAGED_STARTUP_STYLE:i?'
        '`html:not(:has(.monaco-workbench)){background-color:${tse["editor.background"]}}`:"",'
        'WORKBENCH_WEB_CONFIGURATION:h(oe),WORKBENCH_AUTH_SESSION:',
    )
    html = replace_once(
        (app / WORKBENCH_HTML).read_text(encoding="utf-8"), "\t<head>\n",
        '\t<head>\n\t\t<style id="kk-studio-managed-startup">{{WORKBENCH_MANAGED_STARTUP_STYLE}}</style>\n',
    )
    # WorkbenchThemeService: the KK seed is for its own theme only. Explicit alternatives
    # continue through the native cache / preferred scheme path rather than getting a KK seed.
    workbench = replace_once(
        (app / WORKBENCH).read_text(encoding="utf-8"),
        "if(!b){let W=r.options?.initialColorTheme;",
        'if(!b&&(!r.options?.productConfiguration?.studioManagedView||'
        'y===r.options.configurationDefaults?.["workbench.colorTheme"])){let W=r.options?.initialColorTheme;',
    )
    return {path: text.encode("utf-8") for path, text in (
        (SERVER_MAIN, server), (WORKBENCH_HTML, html), (WORKBENCH, emit_workbench_ready(workbench)),
    )}
