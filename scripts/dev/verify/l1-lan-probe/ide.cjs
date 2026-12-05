'use strict';

const fs = require('node:fs/promises');
const path = require('node:path');

const WORKBENCH = '.monaco-workbench';
const EDITOR = '.monaco-editor .view-lines:visible';
const EDITED_MARKER = 'L1EditedLine';
const SEARCH_MARKER = 'L1UniqueSearchMarker';
const TERMINAL_MARKER = 'L1TerminalMarker';

function errorMessage(error) {
  return error instanceof Error ? error.message : String(error);
}

function notRun(reason) {
  return { ok: false, status: 'not-run', reason };
}

async function waitForEditorText(page, expected, timeout = 12_000) {
  await page.waitForFunction((text) => {
    return [...document.querySelectorAll('.monaco-editor .view-lines')].some((lines) =>
      lines.checkVisibility() && lines.textContent.replaceAll('\u00a0', ' ').includes(text));
  }, expected, { timeout });
}

async function openFile(page, name, expectedText) {
  const row = page.locator('.explorer-folders-view .monaco-list-row').filter({ hasText: name }).first();
  if (!(await row.isVisible())) await page.keyboard.press('Control+Shift+e');
  await row.dblclick({ timeout: 15_000 });
  await page.locator(EDITOR).first().waitFor({ state: 'visible', timeout: 12_000 });
  await waitForEditorText(page, expectedText);
}

async function command(page, name) {
  await page.keyboard.press('F1');
  await page.locator('.quick-input-widget input.input').first().fill(`>${name}`);
  await page.locator('.quick-input-list .monaco-list-row').filter({ hasText: name }).first().click();
}

async function probeIde(browser, base, reports, label) {
  if (!['bridge', 'localhost'].includes(label)) {
    throw new Error('label must be bridge or localhost');
  }
  if (typeof base !== 'string') {
    throw new Error('base must be an HTTP root URL string');
  }
  const baseUrl = new URL(base);
  if (baseUrl.protocol !== 'http:' || !baseUrl.port || baseUrl.pathname !== '/' || baseUrl.search || baseUrl.hash
    || baseUrl.username || baseUrl.password) {
    throw new Error('base must be an HTTP root URL with an explicit port');
  }
  if (typeof reports !== 'string' || reports.length === 0) {
    throw new Error('reports must be a non-empty path');
  }

  await fs.mkdir(reports, { recursive: true });
  const result = {
    label,
    base: baseUrl.href,
    secureContext: { ok: false, expected: label === 'localhost', status: 'not-run' },
    load: notRun('browser setup has not completed'),
    openEditSave: notRun('secure-context check has not completed'),
    search: notRun('secure-context check has not completed'),
    terminal: notRun('secure-context check has not completed'),
    webview: notRun('secure-context check has not completed'),
    refresh: notRun('secure-context check has not completed'),
    screenshots: {},
  };
  const diagnostics = { label, base: baseUrl.href, consoleErrors: [], failedRequests: [], pageErrors: [] };
  const reportPath = (name) => path.join(reports, `ide-${label}-${name}`);
  let context;
  let page;
  let webviewScreenshotTaken = false;

  const takeScreenshot = async (name, targetPage = page) => {
    if (!targetPage || targetPage.isClosed()) {
      return;
    }
    const file = reportPath(`${name}.png`);
    try {
      await targetPage.screenshot({ path: file, fullPage: false, timeout: 8_000 });
      result.screenshots[name] = file;
    } catch (error) {
      result.screenshots[name] = { ok: false, error: errorMessage(error) };
    }
  };

  const runCase = async (name, action) => {
    try {
      result[name] = { ok: true, status: 'passed', ...(await action()) };
    } catch (error) {
      result[name] = { ok: false, status: 'failed', error: errorMessage(error) };
      await takeScreenshot(`${name}-failed`);
      await page.keyboard.press('Escape');
    }
  };

  try {
    context = await browser.newContext({
      serviceWorkers: 'allow',
      viewport: { width: 1440, height: 900 },
    });
    await context.route('**/*', async (route) => {
      let requestUrl;
      try {
        requestUrl = new URL(route.request().url());
      } catch {
        await route.abort();
        return;
      }
      if (requestUrl.protocol === 'http:' && requestUrl.origin === baseUrl.origin) {
        await route.continue();
      } else {
        await route.abort();
      }
    });
    await context.routeWebSocket((target) => target.protocol !== 'ws:' || target.host !== baseUrl.host,
      (socket) => socket.close());

    page = await context.newPage();
    page.setDefaultTimeout(10_000);
    page.on('console', (message) => {
      if (message.type() === 'error') {
        diagnostics.consoleErrors.push({ text: message.text(), location: message.location() });
      }
    });
    page.on('requestfailed', (request) => {
      diagnostics.failedRequests.push({
        url: request.url(),
        method: request.method(),
        failure: request.failure()?.errorText ?? null,
      });
    });
    page.on('pageerror', (error) => {
      diagnostics.pageErrors.push({ name: error.name, message: error.message, stack: error.stack ?? null });
    });

    try {
      const response = await page.goto(baseUrl.href, { waitUntil: 'domcontentloaded', timeout: 30_000 });
      if (!response || !response.ok()) {
        throw new Error(`code-server root returned HTTP ${response?.status() ?? 'no response'}`);
      }
      await page.locator(WORKBENCH).first().waitFor({ state: 'visible', timeout: 45_000 });
      if (new URL(page.url()).origin !== baseUrl.origin) {
        throw new Error(`workbench navigated outside the supplied origin: ${page.url()}`);
      }
      result.load = { ok: true, status: 'passed', httpStatus: response.status(), workbenchVisible: true, url: page.url() };
    } catch (error) {
      result.load = { ok: false, status: 'failed', error: errorMessage(error), workbenchVisible: false, url: page.url() };
      const reason = `load failed: ${errorMessage(error)}`;
      result.secureContext = { ...result.secureContext, status: 'not-run', reason };
      for (const name of ['openEditSave', 'search', 'terminal', 'webview', 'refresh']) {
        result[name] = notRun(reason);
      }
      result.setup = { ok: false, error: reason };
      return result;
    }

    const isSecureContext = await page.evaluate(() => window.isSecureContext);
    result.secureContext = {
      ok: isSecureContext === result.secureContext.expected,
      status: isSecureContext === result.secureContext.expected ? 'passed' : 'failed',
      expected: result.secureContext.expected,
      actual: isSecureContext,
      origin: new URL(page.url()).origin,
    };
    if (!result.secureContext.ok) {
      const reason = `expected isSecureContext=${result.secureContext.expected}, observed ${isSecureContext}`;
      for (const name of ['openEditSave', 'search', 'terminal', 'webview', 'refresh']) {
        result[name] = notRun(reason);
      }
      result.setup = { ok: false, error: reason };
      return result;
    }

    await runCase('openEditSave', async () => {
      await openFile(page, 'probe.md', 'L1PreviewBody');
      const initialText = (await page.locator(EDITOR).first().innerText()).replaceAll('\u00a0', ' ');
      if (!initialText.includes('# L1 Preview') || !initialText.includes('L1PreviewBody')) {
        throw new Error(`probe.md did not contain the expected fixture text: ${JSON.stringify(initialText)}`);
      }
      await page.locator(EDITOR).first().click();
      await page.keyboard.press('Control+End');
      await page.keyboard.press('Enter');
      await page.keyboard.insertText(EDITED_MARKER);
      await waitForEditorText(page, EDITED_MARKER);
      await page.keyboard.press('Control+s');
      await page.waitForFunction(() => !document.querySelector('.tab.dirty'), null, { timeout: 12_000 });
      return { opened: 'probe.md', fixtureTextVerified: true, edited: true, saved: true, appendedLine: EDITED_MARKER };
    });

    await runCase('search', async () => {
      await page.keyboard.press('Control+Shift+f');
      const searchInput = page.locator('.search-view .search-widget textarea[placeholder="Search"]').first();
      await searchInput.waitFor({ state: 'visible', timeout: 10_000 });
      await searchInput.fill(SEARCH_MARKER);
      await page.keyboard.press('Enter');
      await page.waitForFunction(({ marker }) => {
        const content = document.querySelector('.search-view')?.innerText ?? '';
        return content.includes(marker) && content.includes('search.txt');
      }, { marker: SEARCH_MARKER }, { timeout: 15_000 });
      const results = await page.locator('.search-view').innerText();
      const match = page.locator('.search-view .monaco-list-row').filter({ hasText: SEARCH_MARKER }).first();
      if (await match.count()) {
        await match.click();
      } else {
        await page.locator('.search-view').getByText(SEARCH_MARKER, { exact: false }).first().click();
      }
      await waitForEditorText(page, SEARCH_MARKER);
      const editorText = await page.locator(EDITOR).first().innerText();
      if (!editorText.includes(SEARCH_MARKER)) {
        throw new Error('search result opened without the expected file content');
      }
      return { query: SEARCH_MARKER, hitFile: 'search.txt', hitTextVerified: results.includes(SEARCH_MARKER), openedContentVerified: true };
    });

    await runCase('terminal', async () => {
      const xterm = page.locator('.terminal-wrapper .xterm').first();
      if (!(await xterm.isVisible())) await command(page, 'Terminal: Create New Terminal');
      await xterm.waitFor({ state: 'visible', timeout: 30_000 });
      await xterm.click({ position: { x: 40, y: 20 } });
      await page.keyboard.type("printf '%s%s\\n' L1Terminal Marker");
      await page.keyboard.press('Enter');
      await page.waitForFunction(({ marker }) => {
        const output = document.querySelector('.terminal-wrapper .xterm-rows')?.textContent ?? '';
        return output.includes(marker);
      }, { marker: TERMINAL_MARKER }, { timeout: 20_000 });
      const output = await page.locator('.terminal-wrapper .xterm-rows').innerText();
      return { commandExecuted: true, marker: TERMINAL_MARKER, markerOccurrences: output.split(TERMINAL_MARKER).length - 1, observedInXterm: true };
    });

    if (result.openEditSave.ok) {
      await runCase('refresh', async () => {
        await openFile(page, 'probe.md', EDITED_MARKER);
        await page.reload({ waitUntil: 'domcontentloaded', timeout: 30_000 });
        await page.locator(WORKBENCH).first().waitFor({ state: 'visible', timeout: 45_000 });
        let automaticRestore;
        try {
          await waitForEditorText(page, EDITED_MARKER);
          automaticRestore = { ok: true };
        } catch (error) {
          automaticRestore = { ok: false, error: errorMessage(error) };
          await takeScreenshot('refresh-no-active-editor');
        }
        // Tab layout persistence is a separate observation from retrieving the saved file.
        result.automaticRestore = automaticRestore;
        await openFile(page, 'probe.md', EDITED_MARKER);
        return { savedContentVerified: true, reopenedFile: 'probe.md', marker: EDITED_MARKER };
      });
    } else {
      result.refresh = notRun('open/edit/save did not pass, so saved content is unavailable for refresh verification');
    }
    await takeScreenshot('workbench');

    await runCase('webview', async () => {
      await openFile(page, 'probe.md', 'L1PreviewBody');
      const firstError = diagnostics.consoleErrors.length;
      await command(page, 'Markdown: Open Preview');
      const deadline = Date.now() + 20_000;
      let rendered = null;
      while (Date.now() < deadline) {
        const webviewError = diagnostics.consoleErrors.slice(firstError).find(({ text }) => text.includes('webviews will not work'));
        if (webviewError) throw new Error(webviewError.text.split('\n')[0]);
        for (const frame of page.frames()) {
          if (frame === page.mainFrame()) {
            continue;
          }
          try {
            const body = await frame.locator('body').innerText({ timeout: 500 });
            if (body.includes('L1PreviewBody')) {
              rendered = { frame, body };
              break;
            }
          } catch {
            // A newly created or cross-origin frame may not have a readable body yet.
          }
        }
        if (rendered) {
          break;
        }
        await page.waitForTimeout(250);
      }
      if (!rendered) {
        const alerts = await page.locator('.notifications-toasts, .monaco-workbench .notifications-list-container').allInnerTexts().catch(() => []);
        throw new Error(`Markdown Preview did not render L1PreviewBody in a webview iframe; visible notifications: ${JSON.stringify(alerts)}`);
      }
      const element = await rendered.frame.frameElement();
      try {
        const screenshot = reportPath('webview.png');
        await element.screenshot({ path: screenshot, timeout: 8_000 });
        result.screenshots.webview = screenshot;
        webviewScreenshotTaken = true;
      } finally {
        await element.dispose();
      }
      return { renderedMarker: 'L1PreviewBody', renderedInIframe: true, frameUrl: rendered.frame.url() };
    });

  } catch (error) {
    result.setup = { ok: false, error: errorMessage(error) };
    for (const name of ['openEditSave', 'search', 'terminal', 'webview', 'refresh']) {
      if (result[name].status === 'not-run' && result[name].reason === 'secure-context check has not completed') {
        result[name] = notRun(`browser setup failed: ${errorMessage(error)}`);
      }
    }
  } finally {
    if (page && !page.isClosed()) {
      if (!result.screenshots.workbench) await takeScreenshot('workbench');
      if (!webviewScreenshotTaken) {
        await takeScreenshot('webview');
      }
    }
    if (context) {
      try {
        await context.close();
      } catch (error) {
        result.cleanupError = errorMessage(error);
      }
    }
    try {
      await fs.writeFile(reportPath('console.json'), `${JSON.stringify(diagnostics, null, 2)}\n`, 'utf8');
      result.diagnostics = reportPath('console.json');
    } catch (error) {
      result.diagnosticsError = errorMessage(error);
    }
  }

  return result;
}

module.exports = probeIde;
