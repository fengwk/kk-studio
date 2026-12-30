// @vitest-environment node

import { createRequire } from 'node:module'
import { execFileSync } from 'node:child_process'
import { chromium } from '@playwright/test'
import { writeFileSync } from 'node:fs'
import manifest from '../../../package.json'
import { expect, it, vi } from 'vitest'
import { createApplicationEventMuxChannel } from '@/platform/app-events/channel'
import { ApplicationEventManager, type FileGrantIntent } from '@/platform/app-events/manager'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { daemonConnections } from './daemon-connections'
import { queryTempUpload, readTempFile, uploadTempFile, type TempFileConnection } from './tempFile'

function required(name: string): string {
  const value = process.env[name]
  if (!value) throw new Error(`Missing ${name}`)
  return value
}

it.skipIf(!process.env.KK_TEMP_INTEROP_PHASE || process.env.KK_TEMP_INTEROP_PHASE === 'rtc')('uses production file grants and protobuf streams', async () => {
  const origin = required('KK_TEMP_INTEROP_ORIGIN')
  const cookie = required('KK_TEMP_INTEROP_COOKIE')
  // jsdom's WebSocket dependency supplies a Node carrier with an explicit test Cookie and Origin.
  const require = createRequire(import.meta.url)
  const { WebSocket: Socket } = createRequire(require.resolve('jsdom'))('undici') as {
    WebSocket: new (url: string, options: object) => WebSocket
  }
  const url = new URL('/ws/client', origin)
  url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:'
  url.searchParams.set('build', manifest.version)
  const manager = new ApplicationEventManager({
    url: url.href,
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
  const threadId = required('KK_TEMP_INTEROP_THREAD')
  const operationId = '77777777-7777-4777-8777-777777777777'
  const upload = { mode: 'upload', chatSpaceId, environmentId, cwd, sessionId, threadId, operationId } as const
  async function transfer<T>(intent: FileGrantIntent, run: (connection: TempFileConnection) => Promise<T>): Promise<T> {
    const target = await manager.requestFileGrant(intent)
    const stopMaintaining = await manager.maintainFileGrant(intent)
    const connection: TempFileConnection = {
      openStream: (type, params, priority, signal) => daemonConnections.openStream(target, type, params, priority, signal, manager),
    }
    try {
      return await run(connection)
    } finally {
      stopMaintaining()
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
      const read = {
        mode: 'read', chatSpaceId, receiptId: required('KK_TEMP_INTEROP_RECEIPT'),
        operationId: crypto.randomUUID(),
      } as const
      if (phase === 'removed') {
        await expect(transfer(read, connection => readTempFile(connection, read.operationId, () => {
          throw new Error('removed entry must not return bytes')
        }))).rejects.toMatchObject({ status: 'REMOVED' })
      } else {
        await expect(manager.requestFileGrant(read)).rejects.toMatchObject({
          status: phase === 'offline' ? 'OFFLINE' : 'EXPIRED',
        })
      }
      return
    }
    const otherSession = required('KK_TEMP_INTEROP_OTHER_SESSION')
    const otherSpace = required('KK_TEMP_INTEROP_OTHER_SPACE')
    await expect(manager.requestFileGrant({ ...upload, sessionId: otherSession })).rejects.toMatchObject({ status: 'DENIED' })
    await expect(manager.requestFileGrant({ ...upload, chatSpaceId: otherSpace })).rejects.toMatchObject({ status: 'DENIED' })
    await expect(manager.requestFileGrant({ ...upload, cwd: cwd + '-mismatch' })).rejects.toMatchObject({ status: 'DENIED' })

    const createIntent = {
      mode: 'upload', chatSpaceId, environmentId, cwd, operationId,
      createKey: '88888888-8888-4888-8888-888888888888',
    } as const
    await expect(transfer(createIntent, connection => queryTempUpload(connection, operationId)))
      .rejects.toMatchObject({ status: 'NOT_PUBLISHED' })

    const draftFile = new File(['draft bytes'], 'draft.txt', { type: 'text/plain' })
    const draft = await transfer(createIntent, connection => uploadTempFile(connection, operationId, draftFile))
    expect(await transfer(createIntent, connection => queryTempUpload(connection, operationId))).toMatchObject({
      receiptId: draft.receiptId,
    })
    await expect(transfer({ ...createIntent, createKey: '99999999-9999-4999-9999-999999999999' },
      connection => queryTempUpload(connection, operationId))).rejects.toMatchObject({ status: 'NOT_PUBLISHED' })

    const payload = new TextEncoder().encode('studio-typescript-go-temp\n'.repeat(16_384))
    const file = new File([payload], 'attachment.txt', { type: 'text/plain' })
    const progress: number[] = []
    const result = await transfer(upload, connection => uploadTempFile(connection, operationId, file,
      sent => progress.push(sent)))
    expect(progress[0]).toBe(0)
    expect(progress.length).toBeGreaterThan(2)
    expect(progress.at(-1)).toBe(payload.length)
    expect(await transfer(upload, connection => queryTempUpload(connection, operationId)))
      .toMatchObject({ receiptId: result.receiptId })
    expect(await transfer(upload, connection => uploadTempFile(connection, operationId, file, () => {
      throw new Error('replay should not send bytes')
    }))).toMatchObject({ receiptId: result.receiptId })

    const read = {
      mode: 'read', chatSpaceId, receiptId: result.receiptId, operationId: crypto.randomUUID(),
    } as const
    await expect(manager.requestFileGrant({ ...read, chatSpaceId: otherSpace })).rejects.toMatchObject({ status: 'DENIED' })
    const chunks: Buffer[] = []
    await transfer(read, connection => readTempFile(connection, read.operationId, chunk => {
      chunks.push(Buffer.from(chunk))
    }))
    expect(Buffer.concat(chunks)).toEqual(Buffer.from(payload))
    expect(isCanonicalPositiveSigned64(result.receiptId)).toBe(true)
    expect(isCanonicalPositiveSigned64(draft.receiptId)).toBe(true)
    writeFileSync(required('KK_TEMP_INTEROP_RECEIPT_FILE'), `${result.receiptId}\n${draft.receiptId}`)
  } finally {
    unsub()
    manager.disconnect()
    vi.unstubAllGlobals()
  }
}, 25_000)

it.skipIf(process.env.KK_TEMP_INTEROP_PHASE !== 'rtc')('uses scoped grants for relay-first and P2P file transfers', async () => {
  const origin = required('KK_TEMP_INTEROP_ORIGIN')
  const bundle = execFileSync('node_modules/.bin/esbuild', [
    'src/test-support/relay.rtc.fixture.ts', '--bundle', '--platform=browser', '--global-name=RTCProbe',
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
    const intent = {
      mode: 'upload', chatSpaceId: required('KK_TEMP_INTEROP_SPACE'), environmentId: required('KK_TEMP_INTEROP_ENV'),
      cwd: required('KK_TEMP_INTEROP_CWD'), sessionId: required('KK_TEMP_INTEROP_SESSION'),
      threadId: required('KK_TEMP_INTEROP_THREAD'),
    } as const
    for (const mode of ['direct', 'fallback'] as const) {
      await page.goto(`${origin}/actuator/health`)
      await page.addScriptTag({ content: bundle })
      const result = await page.evaluate(({ mode, intent }) => {
        const { RTCProbe } = globalThis as typeof globalThis & { RTCProbe: typeof import('@/test-support/relay.rtc.fixture') }
        return RTCProbe.probeRtc({ ...intent, operationId: crypto.randomUUID() }, mode)
      }, { mode, intent }).catch(error => {
        throw new Error(`${mode}: ${String(error)}; ${socketErrors.join('; ')}`)
      })
      expect(result.firstRoute).toBe('Relay')
      expect(result.route).toBe(mode === 'direct' ? 'P2P' : 'Relay')
      expect(isCanonicalPositiveSigned64(result.receipt), `Invalid ${mode} Temp receipt ID`).toBe(true)
      expect(result.publicKey).toMatch(/^[A-Za-z0-9_-]{43}$/)
      expect(result.target.daemonPublicKey).toMatch(/^[A-Za-z0-9_-]{43}$/)
      expect(result.target.p2p).not.toBeNull()
      expect(result.peerGrants.length).toBeGreaterThan(0)
      expect(result.peerGrants).toContainEqual(result.target)
      expect(result.answers).toBeGreaterThan(0)
      expect(result.answerFailures).toBe(mode === 'fallback' ? result.answers : 0)
      if (mode === 'direct') expect(result.records).toBeGreaterThan(0)
      else expect(result.records).toBe(0)
    }
  } finally {
    await browser.close()
  }
}, 30_000)
