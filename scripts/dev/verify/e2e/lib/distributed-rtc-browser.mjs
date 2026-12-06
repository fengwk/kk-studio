import { execFileSync } from 'node:child_process'
import { createRequire } from 'node:module'
import path from 'node:path'

import { loginStudio } from './http.mjs'
import { REPO_ROOT } from '../../../lib/repo-root.mjs'

const requireFromFrontend = createRequire(path.join(REPO_ROOT, 'frontend/package.json'))
/** Exercise the production relay fixture in real Chromium against Studio A's TLS ingress. */
export async function runDistributedRtcBrowserProbe({ baseUrl, environmentId, chatSpaceId, mode }) {
  const fixture = path.join(REPO_ROOT, 'frontend/src/platform/mux/relay.rtc.fixture.ts')
  const bundle = execFileSync(path.join(REPO_ROOT, 'frontend/node_modules/.bin/esbuild'), [
    fixture,
    '--bundle',
    '--platform=browser',
    '--global-name=RTCProbe',
    `--tsconfig=${path.join(REPO_ROOT, 'frontend/tsconfig.app.json')}`,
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
    await page.goto(`${baseUrl}/actuator/health`)
    await page.addScriptTag({ content: bundle })
    return await page.evaluate(({ mode, intent }) => {
      const { RTCProbe } = globalThis
      return RTCProbe.probeRtc(intent, mode)
    }, {
      mode,
      intent: {
        mode: 'upload',
        environmentId,
        chatSpaceId,
        cwd: '/workspace',
        createKey: crypto.randomUUID(),
        operationId: crypto.randomUUID(),
      },
    })
  } finally {
    await browser.close()
  }
}

export function distributedRtcBrowserBaseUrl() {
  const port = process.env.DISTRIBUTED_HTTPS_A_PORT ?? '18482'
  return `https://127.0.0.1:${port}`
}
