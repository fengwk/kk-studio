#!/usr/bin/env python3
"""Probe the locally rebuilt managed runtime through its real loopback view routes."""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import re
import secrets
import signal
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path
from urllib.request import ProxyHandler, Request, build_opener
from uuid import uuid4

sys.dont_write_bytecode = True

from playwright.async_api import TimeoutError as PlaywrightTimeoutError, async_playwright

from build_managed import ARCHIVE_ROOT, DERIVED_ARCHIVE, THEME_PATH, build_managed, read_json
from managed_startup import STARTUP_COLOR_IDS
from probe_ready import WORKBENCH_MODULE_URL, probe_ready
from theme_compiler import format_json_bytes


@contextmanager
def run_runtime(runtime: Path, scratch: Path, token: str):
    log = scratch / "runtime.log"
    config = scratch / "config.yaml"
    config.write_text("{}\n", encoding="utf-8")
    home = scratch / "home"
    home.mkdir()
    env = {
        "HOME": str(home),
        "TMPDIR": str(scratch),
        "PATH": os.defpath,
        "KK_STUDIO_IDE_MANAGEMENT_TOKEN": token,
    }
    with log.open("wb") as output:
        process = subprocess.Popen(
            [runtime / "lib/node", runtime / "out/node/entry.js",
             "--config", config, "--bind-addr", "127.0.0.1:0", "--auth", "none",
             "--user-data-dir", scratch / "user-data", "--extensions-dir", scratch / "extensions",
             "--disable-telemetry", "--disable-update-check", "--disable-workspace-trust",
             "--disable-getting-started-override"],
            cwd=scratch, env=env, stdout=output, stderr=subprocess.STDOUT, start_new_session=True,
        )
        try:
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline and process.poll() is None:
                address = re.search(r"HTTP server listening on (http://127\.0\.0\.1:\d+)", log.read_text())
                if address:
                    yield address[1]
                    return
                time.sleep(0.05)
            raise RuntimeError(f"Temporary code-server did not start:\n{log.read_text()}")
        finally:
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGTERM)
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait()


def register_view(origin: str, token: str, workspace: Path, theme: str | None = None, *, epoch: str) -> str:
    settings = {"workbench.colorTheme": theme} if theme else {}
    workspace.write_bytes(format_json_bytes({"folders": [], "settings": settings}))
    view_id = str(uuid4())
    request = Request(
        f"{origin}/__kk/ide/views/{view_id}",
        data=format_json_bytes({"bindingEpoch": epoch, "workspacePath": str(workspace)}),
        headers={"Content-Type": "application/json", "x-kk-studio-management-token": token},
    )
    with build_opener(ProxyHandler({})).open(request, timeout=20) as response:
        binding = json.load(response)
    if binding["viewId"] != view_id or binding["bindingEpoch"] != epoch or binding["state"] != "OPEN":
        raise RuntimeError(f"Unexpected managed view registration: {binding}")
    return f"{origin}/__kk/ide/view/{view_id}/{epoch}/"


WORKBENCH_BACKGROUND = "--vscode-editor-background"


async def expect_workbench_color(page, expected: str, name: str = WORKBENCH_BACKGROUND) -> str:
    try:
        return await (await page.wait_for_function(
            """([name, expected]) => {
                const workbench = document.querySelector('.monaco-workbench');
                if (!workbench) return false;
                const color = getComputedStyle(workbench).getPropertyValue(name).trim().toLowerCase();
                return color === expected && color;
            }""",
            arg=[name, expected], timeout=30_000,
        )).json_value()
    except PlaywrightTimeoutError as exc:
        actual = await page.evaluate("""name => {
            const workbench = document.querySelector('.monaco-workbench');
            return workbench && getComputedStyle(workbench).getPropertyValue(name).trim();
        }""", name)
        raise AssertionError(f"Expected {name} {expected}, observed {actual}") from exc


async def observe_startup(context, page, url: str) -> dict:
    requested, release, continued = asyncio.Event(), asyncio.Event(), asyncio.Event()

    async def hold_workbench(route):
        requested.set()
        await release.wait()
        await route.continue_()
        continued.set()

    await page.route(WORKBENCH_MODULE_URL, hold_workbench)
    try:
        await page.goto(url, wait_until="commit")
        await asyncio.wait_for(requested.wait(), timeout=15)
        await page.wait_for_function("""() => [...document.styleSheets].some(
            sheet => sheet.href?.endsWith('/workbench.css'))""")
        config = json.loads(await page.locator("#vscode-workbench-web-configuration").get_attribute("data-settings"))
        has_startup_style = bool(await page.locator("#kk-studio-managed-startup").text_content())

        # Sample actual pixels while the stylesheet is present but the workbench module is blocked.
        cdp = await context.new_cdp_session(page)
        png = (await cdp.send("Page.captureScreenshot", {
            "clip": {"x": 640, "y": 360, "width": 1, "height": 1, "scale": 1},
        }))["data"]
        await cdp.detach()
        pixel = await page.evaluate("""async (png) => {
            const image = new Image();
            image.src = 'data:image/png;base64,' + png;
            await image.decode();
            const ctx = new OffscreenCanvas(1, 1).getContext('2d');
            ctx.drawImage(image, 0, 0);
            return Array.from(ctx.getImageData(0, 0, 1, 1).data);
        }""", png)
    finally:
        release.set()
    await asyncio.wait_for(continued.wait(), timeout=15)
    await page.unroute(WORKBENCH_MODULE_URL, hold_workbench)
    return {
        "configurationDefault": (config.get("configurationDefaults") or {}).get("workbench.colorTheme"),
        "initialColorTheme": config.get("initialColorTheme"),
        "base": config["serverBasePath"],
        "hasStartupStyle": has_startup_style,
        "pixelRgba": pixel,
    }


async def probe_browser(chromium: Path, origin: str, views: dict[str, str], theme: dict, scratch: Path) -> dict:
    async with async_playwright() as playwright:
        browser = await playwright.chromium.launch(
            executable_path=str(chromium),
            env={"HOME": str(scratch / "home"), "TMPDIR": str(scratch), "PATH": os.defpath},
            args=["--disable-background-networking"],
        )
        try:
            context = await browser.new_context(
                service_workers="block", color_scheme="light", viewport={"width": 1280, "height": 720},
            )

            page = await context.new_page()
            startup = await observe_startup(context, page, views["default"])
            expected_colors = theme["colors"]
            expected_dark = expected_colors["editor.background"]
            expected_pixel = [*bytes.fromhex(expected_dark[1:]), 255]
            if startup != {
                "configurationDefault": theme["name"],
                "initialColorTheme": {"themeType": "dark", "colors": {
                    key: expected_colors[key] for key in STARTUP_COLOR_IDS
                }},
                "base": ".", "hasStartupStyle": True, "pixelRgba": expected_pixel,
            }:
                raise AssertionError(f"Unexpected managed startup: {startup}")

            # A non-palette color distinguishes the loaded theme from the initial seed.
            await expect_workbench_color(page, expected_colors["button.background"], "--vscode-button-background")
            mismatches = await page.locator(".monaco-workbench").evaluate(r"""(workbench, colors) => {
                const styles = getComputedStyle(workbench);
                const sample = document.createElement('span').style;
                const rgba = (color) => {
                    sample.color = '';
                    sample.color = color;
                    const parts = sample.color.match(/[\d.]+/g)?.map(Number);
                    if (parts) return [parts[0], parts[1], parts[2], Math.round((parts[3] ?? 1) * 255)];
                    return [];
                };
                return Object.entries(colors).flatMap(([id, value]) => {
                    const actual = styles.getPropertyValue('--vscode-' + id.replaceAll('.', '-')).trim();
                    const decoded = rgba(actual);
                    // VS Code serializes translucent colors with rounded CSS alpha.
                    const expected = rgba(value);
                    const match = expected.length === 4 &&
                        expected.every((part, i) => Math.abs(decoded[i] - part) <= (i === 3 ? 1 : 0));
                    return match ? [] : [`${id}: ${actual} != ${value}`];
                });
            }""", expected_colors)
            if mismatches:
                raise AssertionError(f"Wrong or missing native theme colors: {', '.join(mismatches)}")

            plain = await context.new_page()
            await plain.set_extra_http_headers({"x-kk-managed-view": "1"})
            plain_startup = await observe_startup(context, plain, f"{origin}/?ew=true")
            if (plain_startup["configurationDefault"] is not None or plain_startup["initialColorTheme"] is not None
                    or plain_startup["hasStartupStyle"] or plain_startup["pixelRgba"] != [255, 255, 255, 255]):
                raise AssertionError(f"Standalone request received managed colors: {plain_startup}")
            await plain.close()

            await page.goto(views["dark"], wait_until="commit")
            await expect_workbench_color(page, expected_dark)
            light_page = await context.new_page()
            await light_page.goto(views["light"], wait_until="commit")
            light_color = await expect_workbench_color(light_page, "#ffffff")
            light_document_background = await light_page.evaluate("getComputedStyle(document.documentElement).backgroundColor")
            if light_document_background != "rgba(0, 0, 0, 0)":
                raise AssertionError(f"The startup style still affects the light workbench: {light_document_background}")
            await page.reload(wait_until="commit")
            dark_after_light = await expect_workbench_color(page, expected_dark)
            await light_page.reload(wait_until="commit")
            light_after_dark = await expect_workbench_color(light_page, light_color)

            default_page = await context.new_page()
            await default_page.goto(views["default"], wait_until="commit")
            default_color = await expect_workbench_color(default_page, expected_dark)

            settings = scratch / "user-data/User/settings.json"
            settings.parent.mkdir(parents=True, exist_ok=True)
            settings.write_bytes(format_json_bytes({"workbench.colorTheme": "Light Modern"}))
            shared_page = await context.new_page()
            await shared_page.goto(views["shared"], wait_until="commit")
            shared_color = await expect_workbench_color(shared_page, light_color)
            await default_page.reload(wait_until="commit")
            user_color_on_reload = await expect_workbench_color(default_page, light_color)
            await page.reload(wait_until="commit")
            workspace_color_after_user_change = await expect_workbench_color(page, expected_dark)
            return {
                "browserVersion": browser.version,
                "managedStartup": startup,
                "standaloneStartup": plain_startup,
                "preWorkbenchPixelAt": [640, 360],
                "lightDocumentBackgroundAfterLayout": light_document_background,
                "nativeCssColorsChecked": len(expected_colors),
                "workbenchReady": await probe_ready(context, origin, views["dark"]),
                "sharedContextWorkspaceOverrides": {
                    "darkAfterLight": dark_after_light,
                    "lightAfterDark": light_after_dark,
                    "noOverrideAfterBoth": default_color,
                    "darkAfterUserPreferenceChange": workspace_color_after_user_change,
                },
                "sharedUserSettingsWithoutWorkspaceOverride": {
                    "firstViewReloaded": user_color_on_reload,
                    "secondView": shared_color,
                },
            }
        finally:
            await browser.close()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", required=True, type=Path, help="Official linux-amd64 tar.gz from the runtime manifest")
    parser.add_argument("--chromium", required=True, type=Path, help="Absolute Chromium binary path; a new temporary profile is used")
    args = parser.parse_args()
    if not args.chromium.is_absolute():
        parser.error("--chromium must be absolute")
    if {name for _, name in socket.if_nameindex()} != {"lo"}:
        parser.error("run in an isolated network namespace with only loopback (see README)")

    with tempfile.TemporaryDirectory(prefix="kk-theme-probe-") as tmp:
        scratch = Path(tmp)
        out = scratch / "build"
        build = build_managed(args.archive, out)
        with tarfile.open(out / DERIVED_ARCHIVE, mode="r:gz") as archive:
            archive.extractall(scratch, filter="data")
        runtime = scratch / ARCHIVE_ROOT
        theme = read_json(runtime / THEME_PATH)
        token = secrets.token_urlsafe(32)
        with run_runtime(runtime, scratch, token) as origin:
            views = {
                # Above Number.MAX_SAFE_INTEGER; the runtime and ready message must preserve all digits.
                name: register_view(origin, token, scratch / f"{name}.code-workspace", selection, epoch="9007199254740993")
                for name, selection in (("default", None), ("dark", theme["name"]),
                                        ("light", "Light Modern"), ("shared", None))
            }
            evidence = asyncio.run(probe_browser(args.chromium, origin, views, theme, scratch))
        print(format_json_bytes({"build": build, "browser": evidence}).decode(), end="")


if __name__ == "__main__":
    main()
