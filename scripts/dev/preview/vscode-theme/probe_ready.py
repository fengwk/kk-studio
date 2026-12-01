"""Observe native Workbench ready messages from a real sandboxed iframe."""

import asyncio

from managed_startup import READY_MESSAGE_TYPE, WORKBENCH

WORKBENCH_MODULE_URL = f"**/{WORKBENCH.as_posix()}"
EDITOR_GROUPS_READY_MARK = "code/restoreEditors/editorGroupsReady"


async def open_parent(context, origin):
    url = f"{origin}/__kk-theme-probe-parent"
    page = await context.new_page()
    await page.route(url, lambda route: route.fulfill(
        content_type="text/html", body="<!DOCTYPE html><title>T4 probe</title>",
    ))
    await page.goto(url)
    await page.evaluate("""({ readyType, nativeMark }) => {
        window.readyMessages = [];
        addEventListener('message', event => {
            if (event.data?.type !== readyType) return;
            const iframe = document.querySelector('iframe');
            const sameOrigin = event.origin === location.origin;
            const frame = sameOrigin ? iframe.contentWindow : null;
            const nativeReady = frame?.performance.getEntriesByName(nativeMark)[0];
            const editor = frame?.document.getElementById('workbench.parts.editor')?.getBoundingClientRect();
            window.readyMessages.push({
                payload: event.data,
                origin: event.origin,
                sourceMatches: event.source === iframe.contentWindow,
                editorSize: editor && [editor.width, editor.height],
                receivedAfterEditorGroupsMs: nativeReady &&
                    frame.performance.now() - nativeReady.startTime,
            });
        });
        window.addEventListener('message', event => {
            if (event.source === document.querySelector('iframe')?.contentWindow &&
                event.data?.type === 'kk-theme-probe-drain') window.drained = true;
        });
    }""", {"readyType": READY_MESSAGE_TYPE, "nativeMark": EDITOR_GROUPS_READY_MARK})
    return page


async def load_frame(page, url):
    async with page.expect_event("framenavigated", predicate=lambda frame: frame.url == url) as navigation:
        await page.evaluate("""url => {
            const iframe = document.createElement('iframe');
            iframe.sandbox = 'allow-scripts allow-same-origin allow-forms allow-popups allow-downloads allow-modals';
            iframe.style.cssText = 'width:98vw;height:95vh;visibility:hidden';
            iframe.src = url;
            document.body.replaceChildren(iframe);
        }""", url)
    return await navigation.value


async def drain_messages(page, frame):
    # A test-only barrier from the same sender, so earlier posts are already dispatched.
    await frame.evaluate("origin => window.parent.postMessage({type:'kk-theme-probe-drain'}, origin)",
                         await page.evaluate("location.origin"))
    await page.wait_for_function("window.drained === true")
    return await page.evaluate("window.readyMessages")


async def probe_ready(context, origin: str, managed_url: str) -> dict:
    page = await open_parent(context, origin)
    requested, release = asyncio.Event(), asyncio.Event()

    async def hold_workbench(route):
        requested.set()
        await release.wait()
        await route.continue_()

    await page.route(WORKBENCH_MODULE_URL, hold_workbench)
    try:
        try:
            frame = await load_frame(page, f"{managed_url}?viewId=forged&bindingEpoch=1")
            await asyncio.wait_for(requested.wait(), timeout=15)
            if await page.evaluate("window.readyMessages.length"):
                raise AssertionError("Ready arrived with the native module blocked")
        finally:
            release.set()
        await page.wait_for_function("window.readyMessages.length > 0", timeout=30_000)
        # Resizing must not emit a new T4 for the already initialized document.
        await page.set_viewport_size({"width": 1090, "height": 690})
        await frame.evaluate("new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))")
        messages = await drain_messages(page, frame)
        view_id, epoch = managed_url.rstrip("/").split("/")[-2:]
        if len(messages) != 1:
            raise AssertionError(f"Expected one ready from the managed document: {messages}")
        ready = messages[0]
        if (
            ready["payload"] != {"type": READY_MESSAGE_TYPE, "viewId": view_id, "bindingEpoch": epoch}
            or ready["origin"] != origin or not ready["sourceMatches"]
            or not ready.get("editorSize") or not all(size > 0 for size in ready["editorSize"])
            or ready.get("receivedAfterEditorGroupsMs", -1) < 0
        ):
            raise AssertionError(f"Wrong ready identity or native timing: {ready}")
    finally:
        await page.close()

    wrong_epoch = managed_url.rsplit("/", 2)[0] + "/1/"
    stale = await context.request.get(wrong_epoch)
    if stale.status != 410:
        raise AssertionError(f"Expected stale binding to return 410: {stale.status}")
    page = await open_parent(context, origin)
    try:
        frame = await load_frame(page, f"{origin}/?ew=true")
        await frame.wait_for_function("mark => performance.getEntriesByName(mark).length > 0",
                                      arg=EDITOR_GROUPS_READY_MARK)
        standalone = await drain_messages(page, frame)
        if standalone:
            raise AssertionError(f"Unexpected ready from standalone Workbench: {standalone}")
    finally:
        await page.close()
    return {
        "beforeModuleCount": 0, "managedCountAfterResize": len(messages), "managed": ready,
        "standaloneCount": len(standalone), "staleBindingHttpStatus": stale.status,
    }
