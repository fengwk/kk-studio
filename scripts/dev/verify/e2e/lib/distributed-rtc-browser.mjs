import { execFileSync } from 'node:child_process'
import { createRequire } from 'node:module'
import path from 'node:path'

import { assert, loginStudio } from './http.mjs'
import { requireEnvironmentId } from './daemon-binding.mjs'
import { assertDistributedId } from './distributed.mjs'
import { REPO_ROOT } from '../../../lib/repo-root.mjs'

const requireFromFrontend = createRequire(path.join(REPO_ROOT, 'client/web/package.json'))
/** Exercise the production browser connection/Temp path in Chromium against a distributed Studio TLS ingress. */
export async function runDistributedRtcBrowserProbe({ baseUrl, environmentId, chatSpaceId, cwd, mode, beforeFileOpen }) {
  requireEnvironmentId(environmentId)
  assertDistributedId(chatSpaceId, 'RTC ChatSpace ID')
  assert(typeof cwd === 'string' && path.posix.isAbsolute(cwd), 'RTC upload requires an absolute workspace')
  const fixture = path.join(REPO_ROOT, 'client/web/src/platform/mux/relay.rtc.fixture.ts')
  const bundle = execFileSync(path.join(REPO_ROOT, 'client/web/node_modules/.bin/esbuild'), [
    fixture,
    '--bundle',
    '--platform=browser',
    '--global-name=RTCProbe',
    `--tsconfig=${path.join(REPO_ROOT, 'client/web/tsconfig.app.json')}`,
  ], { encoding: 'utf8', maxBuffer: 4 * 1024 * 1024 })
  const cookie = await loginStudio(baseUrl)
  const separator = cookie.indexOf('=')
  if (separator < 1) throw new Error('Studio login did not return a session cookie')
  const { chromium } = requireFromFrontend('@playwright/test')
  const browser = await chromium.launch({ channel: 'chromium' })
  try {
    const context = await browser.newContext({ ignoreHTTPSErrors: true })
    await context.addCookies([{
      name: cookie.slice(0, separator),
      value: cookie.slice(separator + 1),
      url: baseUrl,
    }])
    const page = await context.newPage()
    if (beforeFileOpen) {
      await page.exposeFunction('beforeDistributedFileOpen', target => beforeFileOpen(target))
    }
    await page.goto(`${baseUrl}/actuator/health`)
    await page.addScriptTag({ content: bundle })
    const result = await page.evaluate(({ mode, intent }) => {
      const { RTCProbe } = globalThis
      return RTCProbe.probeRtc(intent, mode)
    }, {
      mode,
      intent: {
        mode: 'upload',
        environmentId,
        chatSpaceId,
        cwd,
        createKey: crypto.randomUUID(),
        operationId: crypto.randomUUID(),
      },
    })
    if (mode === 'cut-after-accepted') {
      result.visibleFailure = await page.getByRole('alert').filter({ hasText: result.error }).isVisible()
    }
    return result
  } finally {
    await browser.close()
  }
}

export function distributedRtcBrowserBaseUrl(node = 'a') {
  const port = node === 'b'
    ? process.env.DISTRIBUTED_HTTPS_B_PORT ?? '18483'
    : process.env.DISTRIBUTED_HTTPS_A_PORT ?? '18482'
  return `https://127.0.0.1:${port}`
}
