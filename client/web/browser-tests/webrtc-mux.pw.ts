import { test, expect } from '@playwright/test'
import { execFileSync, spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { fileURLToPath } from 'node:url'

test('Chromium and Go transfer a Noise Mux file over one reliable DataChannel', async ({ page }) => {
  test.setTimeout(150_000)
  const temp = mkdtempSync(join(tmpdir(), 'kk-webrtc-'))
  try {
    const daemon = fileURLToPath(new URL('../../../environment/', import.meta.url))
    const binary = join(temp, 'transport.test')
    const env = { ...process.env, CGO_ENABLED: '0', KK_WEBRTC_BROWSER_PEER: '1' }
    execFileSync('go', ['test', '-c', '-o', binary, './internal/transport'], { cwd: daemon, env, timeout: 120_000 })
    const peer = spawn(binary, ['-test.run=^TestWebRTCBrowserPeer$'], { env, stdio: ['pipe', 'pipe', 'inherit'] })
    const exited = once(peer, 'exit')
    // StdIO carries fixture SDP/credentials; file bytes must flow on the DataChannel.
    const lines = createInterface({ input: peer.stdout })[Symbol.asyncIterator]()
    async function readJSON<T>(): Promise<T> {
      const { value, done } = await lines.next()
      if (done) throw new Error('Go peer ended before signaling completed')
      return JSON.parse(value)
    }
    try {
      const credentials = await readJSON<{ Target: string; Secret: string }>()
      await page.exposeFunction('exchangeWebRTC', async (offer: { SDP: string; Source: string }) => {
        peer.stdin.end(JSON.stringify(offer))
        return await readJSON<string>()
      })
      await page.goto('/browser-tests/webrtc-mux.html')
      await page.waitForFunction(() => typeof window.runWebRTCProbe === 'function')
      expect(await page.evaluate(credentials => window.runWebRTCProbe(credentials), credentials)).toEqual({
        count: 65_536,
        limit: 4096,
      })
      const report: string[] = []
      for (let line = await lines.next(); !line.done; line = await lines.next()) report.push(line.value)
      expect(report).toEqual(['PASS'])
      expect((await exited)[0]).toBe(0)
    } finally {
      peer.kill()
      await exited
    }
  } finally {
    rmSync(temp, { recursive: true, force: true })
  }
})
