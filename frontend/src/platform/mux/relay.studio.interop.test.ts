// @vitest-environment node

import { execFileSync } from 'node:child_process'
import { createRequire } from 'node:module'
import { chromium } from '@playwright/test'
import { writeFileSync } from 'node:fs'
import { expect, it, vi } from 'vitest'
import { createApplicationEventMuxChannel } from '@/shared/app-events/channel'
import { ApplicationEventManager } from '@/shared/app-events/manager'
import type { MuxSession } from './session'
import { queryTempUpload, readTempFile, uploadTempFile, type TempFileIntent } from './tempFile'

function required(name: string): string {
  const value = process.env[name]
  if (!value) throw new Error(`Missing ${name}`)
  return value
}

it.skipIf(!process.env.KK_TEMP_INTEROP_PHASE || process.env.KK_TEMP_INTEROP_PHASE === 'rtc')('uses production /ws/client Temp tickets and reads', async () => {
  const origin = required('KK_TEMP_INTEROP_ORIGIN')
  const cookie = required('KK_TEMP_INTEROP_COOKIE')
  // jsdom's WebSocket dependency supplies a Node carrier with an explicit test Cookie and Origin.
  const require = createRequire(import.meta.url)
  const { WebSocket: Socket } = createRequire(require.resolve('jsdom'))('undici') as {
    WebSocket: new (url: string, options: object) => WebSocket
  }
  const manager = new ApplicationEventManager({
    url: origin.replace('http:', 'ws:') + '/ws/client',
    channelFactory: (url, handlers) => createApplicationEventMuxChannel(url, handlers,
      address => new Socket(address, { headers: { Origin: origin, Cookie: cookie } })),
  })
  let unsub = () => {}
  const connected = new Promise<void>(resolve => {
    unsub = manager.subscribeIdentity(identity => { if (identity != null) resolve() })
  })
  const chatSpaceId = required('KK_TEMP_INTEROP_SPACE')
  const environmentId = required('KK_TEMP_INTEROP_ENV')
  const cwd = required('KK_TEMP_INTEROP_CWD')
  const sessionId = required('KK_TEMP_INTEROP_SESSION')
  const operationId = '77777777-7777-4777-8777-777777777777'
  const upload = { mode: 'upload', chatSpaceId, environmentId, cwd, sessionId, operationId } as const
  async function relay<T>(intent: TempFileIntent, run: (session: MuxSession) => Promise<T>): Promise<T> {
    const session = await manager.openRelay(intent)
    try {
      return await run(session)
    } finally {
      session.close()
    }
  }
  // Only document lifecycle events are stubbed; use Node byte arrays, File and a real socket.
  vi.stubGlobal('window', Object.assign(new EventTarget(), { setTimeout, clearTimeout }))
  vi.stubGlobal('document', new EventTarget())
  try {
    manager.connect()
    await connected
    const phase = required('KK_TEMP_INTEROP_PHASE')
    if (phase !== 'online') {
      const read = { mode: 'read', chatSpaceId, receiptId: required('KK_TEMP_INTEROP_RECEIPT') } as const
      if (phase === 'removed') {
        await expect(relay(read, session => readTempFile(session, () => {
          throw new Error('removed entry must not return bytes')
        }))).rejects.toMatchObject({ status: 'REMOVED' })
      } else {
        await expect(manager.openRelay(read)).rejects.toMatchObject({ status: phase === 'offline' ? 'OFFLINE' : 'EXPIRED' })
      }
      return
    }
    const otherSession = required('KK_TEMP_INTEROP_OTHER_SESSION')
    const otherSpace = required('KK_TEMP_INTEROP_OTHER_SPACE')
    await expect(manager.openRelay({ ...upload, sessionId: otherSession })).rejects.toMatchObject({ status: 'DENIED' })
    await expect(manager.openRelay({ ...upload, chatSpaceId: otherSpace })).rejects.toMatchObject({ status: 'DENIED' })
    await expect(manager.openRelay({ ...upload, cwd: cwd + '-mismatch' })).rejects.toMatchObject({ status: 'DENIED' })
    const encoder = new TextEncoder()
    const decoder = new TextDecoder()
    const newSession = {
      mode: 'upload', chatSpaceId, environmentId, cwd, operationId,
      createKey: '88888888-8888-4888-8888-888888888888',
    } as const
    await expect(relay(newSession, inner => queryTempUpload(inner, operationId)))
      .rejects.toMatchObject({ status: 'NOT_PUBLISHED' })
    await relay(upload, async inner => {
      const invalidUpload = (size: number) => inner.openStream('file', encoder.encode(JSON.stringify({
        mode: 'upload', operationId, name: 'invalid.txt', mediaType: 'text/plain', size,
        sha256: '00'.repeat(32),
      })), 2)
      const quota = invalidUpload(2 ** 31 + 1)
      expect(JSON.parse(decoder.decode(await quota.accepted))).toEqual({ status: 'QUOTA_EXCEEDED' })
      await quota.closeWrite()
      for await (const chunk of quota) expect(chunk).toHaveLength(0)
      const invalid = invalidUpload(3)
      expect(JSON.parse(decoder.decode(await invalid.accepted))).toEqual({ status: 'SEND' })
      await invalid.write(encoder.encode('abc'))
      await invalid.closeWrite()
      const rejected: Buffer[] = []
      for await (const chunk of invalid) rejected.push(Buffer.from(chunk))
      expect(JSON.parse(Buffer.concat(rejected).toString('utf8'))).toEqual({ status: 'DIGEST_MISMATCH' })
    })
    await expect(relay(upload, inner => queryTempUpload(inner, operationId)))
      .rejects.toMatchObject({ status: 'NOT_PUBLISHED' })

    const draftFile = new File(['draft bytes'], 'draft.txt', { type: 'text/plain' })
    const draftReceipt = await relay(newSession, inner => uploadTempFile(inner, operationId, draftFile))
    expect(await relay(newSession, inner => queryTempUpload(inner, operationId))).toBe(draftReceipt)
    await expect(relay({ ...newSession, createKey: '99999999-9999-4999-9999-999999999999' },
      inner => queryTempUpload(inner, operationId))).rejects.toMatchObject({ status: 'NOT_PUBLISHED' })

    const payload = encoder.encode('studio-typescript-go-temp\n'.repeat(16_384))
    const file = new File([payload], 'attachment.txt', { type: 'text/plain' })
    const progress: number[] = []
    const receipt = await relay(upload, inner => uploadTempFile(inner, operationId, file, sent => progress.push(sent)))
    expect(progress[0]).toBe(0)
    expect(progress.length).toBeGreaterThan(2)
    expect(progress.at(-1)).toBe(payload.length)
    expect(await relay(upload, inner => queryTempUpload(inner, operationId))).toBe(receipt)
    expect(await relay(upload, inner => uploadTempFile(inner, operationId, file, () => {
      throw new Error('replay should not send bytes')
    }))).toBe(receipt)
    const read = { mode: 'read', chatSpaceId, receiptId: receipt } as const
    await expect(manager.openRelay({ ...read, chatSpaceId: otherSpace })).rejects.toMatchObject({ status: 'DENIED' })
    const chunks: Buffer[] = []
    await relay(read, inner => readTempFile(inner, chunk => { chunks.push(Buffer.from(chunk)) }))
    expect(Buffer.concat(chunks)).toEqual(Buffer.from(payload))
    writeFileSync(required('KK_TEMP_INTEROP_RECEIPT_FILE'), `${receipt}\n${draftReceipt}`)
  } finally {
    unsub()
    manager.disconnect()
    vi.unstubAllGlobals()
  }
}, 25_000)

it.skipIf(process.env.KK_TEMP_INTEROP_PHASE !== 'rtc')('commits one direct or fallback carrier through production signaling', async () => {
  const origin = required('KK_TEMP_INTEROP_ORIGIN')
  const bundle = execFileSync('node_modules/.bin/esbuild', [
    'src/platform/mux/relay.rtc.fixture.ts', '--bundle', '--platform=browser', '--global-name=RTCProbe',
    '--tsconfig=tsconfig.app.json',
  ], { encoding: 'utf8', maxBuffer: 4 * 1024 * 1024 })
  const browser = await chromium.launch({ channel: 'chromium' })
  try {
    const context = await browser.newContext()
    const cookie = required('KK_TEMP_INTEROP_COOKIE')
    const separator = cookie.indexOf('=')
    await context.addCookies([{ name: cookie.slice(0, separator), value: cookie.slice(separator + 1), url: origin }])
    const page = await context.newPage()
    const socketErrors: string[] = []
    page.on('websocket', socket => socket.on('socketerror', error => socketErrors.push(error)))
    await page.goto(`${origin}/actuator/health`)
    await page.addScriptTag({ content: bundle })
    const intent = {
      mode: 'upload', chatSpaceId: required('KK_TEMP_INTEROP_SPACE'), environmentId: required('KK_TEMP_INTEROP_ENV'),
      cwd: required('KK_TEMP_INTEROP_CWD'), sessionId: required('KK_TEMP_INTEROP_SESSION'),
    } as const
    for (const mode of ['direct', 'fallback', 'wrong-ticket', 'wrong-relay-ticket', 'cut-after-open'] as const) {
      const result = await page.evaluate(({ mode, intent }) => {
        const { RTCProbe } = globalThis as typeof globalThis & { RTCProbe: typeof import('./relay.rtc.fixture') }
        return RTCProbe.probeRtc({ ...intent, operationId: crypto.randomUUID() }, mode)
      }, { mode, intent }).catch(error => {
        throw new Error(`${mode}: ${String(error)}; ${socketErrors.join('; ')}`)
      })
      expect(result.answers).toBe(1)
      if (mode === 'fallback' || mode === 'wrong-relay-ticket') expect(result.records).toBe(0)
      else expect(result.records).toBeGreaterThan(0)
      if (mode === 'wrong-ticket' || mode === 'wrong-relay-ticket') expect(result.rejected).toBe(true)
      else if (mode === 'cut-after-open') expect(result.receipt).toBe('closed')
      else expect(result.receipt).toMatch(/^[0-9a-f-]{36}$/)
    }
  } finally {
    await browser.close()
  }
}, 20_000)
