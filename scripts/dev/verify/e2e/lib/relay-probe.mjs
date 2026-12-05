import { execFileSync } from 'node:child_process'
import { existsSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { randomUUID } from 'node:crypto'

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../../../..')
const frontendRoot = path.join(repoRoot, 'frontend')
const channelEntry = path.join(frontendRoot, 'src/shared/app-events/channel.ts')
const muxEntry = path.join(frontendRoot, 'src/platform/mux/index.ts')
const esbuild = path.join(frontendRoot, 'node_modules/.bin/esbuild')
const DEFAULT_TIMEOUT_MS = 30_000

function assert(condition, message) {
  if (!condition) throw new Error(message)
}

function deferred() {
  let resolve
  let reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  void promise.catch(() => {})
  return { promise, resolve, reject }
}

function within(promise, description, timeoutMs) {
  let timer
  return Promise.race([
    promise,
    new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error(`timed out ${description} after ${timeoutMs}ms`)), timeoutMs)
    }),
  ]).finally(() => clearTimeout(timer))
}

async function loadProductionChannel(tempDir) {
  assert(existsSync(esbuild), 'frontend dependencies are required (missing frontend/node_modules/.bin/esbuild)')
  const entry = path.join(tempDir, 'probe-entry.mjs')
  const output = path.join(tempDir, 'production-channel.mjs')
  writeFileSync(entry, `export { createApplicationEventMuxChannel } from ${JSON.stringify(channelEntry)};\nexport { relayPublicKey } from ${JSON.stringify(muxEntry)};\n`)
  try {
    execFileSync(esbuild, [entry, '--bundle', '--format=esm', '--platform=browser', '--target=node22', `--tsconfig=${path.join(frontendRoot, 'tsconfig.app.json')}`, `--outfile=${output}`], {
      cwd: repoRoot,
      stdio: 'pipe',
    })
  } catch {
    throw new Error('failed to bundle production application event channel')
  }
  try {
    return await import(pathToFileURL(output).href)
  } catch {
    throw new Error('failed to import production application event channel bundle')
  }
}

/**
 * Runs the production browser Mux / Noise relay against the daemon's production FILE echo.
 * Hooks receive only the issued target identity, never the ticket or ticket reference.
 */
export async function runRelayProbe({
  baseUrl,
  environmentId,
  cookie,
  chatSpaceId,
  timeoutMs = DEFAULT_TIMEOUT_MS,
  beforeRelay,
  beforeFileWrite,
}) {
  assert(typeof baseUrl === 'string', 'baseUrl is required')
  let base
  try {
    base = new URL(baseUrl)
  } catch {
    throw new Error('baseUrl must be a valid URL')
  }
  assert((base.protocol === 'http:' || base.protocol === 'https:') && !base.username && !base.password,
    'baseUrl must be an HTTP(S) URL without embedded credentials')
  assert(typeof environmentId === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(environmentId),
    'environmentId must be a UUID')
  assert(typeof chatSpaceId === 'undefined' || (typeof chatSpaceId === 'string'
    && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(chatSpaceId)),
    'chatSpaceId must be a UUID')
  assert(typeof cookie === 'string' && cookie.length > 0, 'cookie is required')
  assert(Number.isSafeInteger(timeoutMs) && timeoutMs > 0, 'timeoutMs must be a positive integer')
  assert(beforeRelay === undefined || typeof beforeRelay === 'function', 'beforeRelay must be a function')
  assert(beforeFileWrite === undefined || typeof beforeFileWrite === 'function', 'beforeFileWrite must be a function')

  const tempDir = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-relay-probe-'))
  let channel
  try {
    const { createApplicationEventMuxChannel, relayPublicKey } = await loadProductionChannel(tempDir)
    const wsUrl = new URL('/ws/client', base)
    wsUrl.protocol = wsUrl.protocol === 'https:' ? 'wss:' : 'ws:'
    const connected = deferred()
    const ticketResult = deferred()
    const channelError = deferred()
    const requestId = randomUUID()
    const origin = base.origin

    channel = createApplicationEventMuxChannel(wsUrl.href, {
      onOpen() {},
      onMessage(message) {
        if (message.type === 'connected') connected.resolve()
        if (message.type === 'relay-ticket-result' && message.requestId === requestId) {
          if (message.issued == null) ticketResult.reject(new Error('relay ticket was not issued'))
          else ticketResult.resolve(message.issued)
        }
        if (message.type === 'error') channelError.reject(new Error(`application event request failed (${message.code})`))
      },
      onClose() { channelError.reject(new Error('application event connection closed')) },
      onProtocolError() { channelError.reject(new Error('application event protocol error')) },
    }, (url) => new WebSocket(url, { headers: { Cookie: cookie, Origin: origin } }))

    await Promise.race([
      within(connected.promise, 'waiting for application connection identity', timeoutMs),
      channelError.promise,
    ])
    const request = {
      type: 'relay-ticket', requestId, environmentId,
      publicKey: relayPublicKey,
      ...(chatSpaceId === undefined ? {} : { chatSpaceId }),
    }
    assert(channel.send(request), 'could not send relay ticket request')
    const issued = await Promise.race([
      within(ticketResult.promise, 'waiting for relay ticket', timeoutMs),
      channelError.promise,
    ])
    assert(issued.target?.environmentId === environmentId, 'issued relay target does not match requested environment')
    const target = Object.freeze({ ...issued.target })

    if (beforeRelay) await within(Promise.resolve().then(() => beforeRelay(target)), 'beforeRelay hook', timeoutMs)
    const inner = await Promise.race([
      within(channel.openRelay(issued), 'opening authenticated inner Noise relay', timeoutMs),
      channelError.promise,
    ])
    try {
      const fileStream = inner.openStream('file', new Uint8Array(), 2)
      const payload = new TextEncoder().encode(`kk-studio-cross-node-relay-probe:${randomUUID()}\n`)
      await within(fileStream.accepted, 'opening production FILE echo stream', timeoutMs)
      if (beforeFileWrite) await within(Promise.resolve().then(() => beforeFileWrite(target)), 'beforeFileWrite hook', timeoutMs)
      await within(fileStream.write(payload), 'writing production FILE echo payload', timeoutMs)
      await within(fileStream.closeWrite(), 'finishing production FILE echo request', timeoutMs)

      const chunks = []
      let total = 0
      await within((async () => {
        for await (const chunk of fileStream) {
          total += chunk.length
          if (total > payload.length) throw new Error('FILE echo returned more data than sent')
          chunks.push(chunk)
        }
      })(), 'reading production FILE echo response', timeoutMs)
      let offset = 0
      for (const chunk of chunks) {
        for (let index = 0; index < chunk.length; index += 1) {
          if (offset >= payload.length || chunk[index] !== payload[offset]) throw new Error('production FILE echo payload did not match')
          offset += 1
        }
      }
      assert(total === payload.length, 'production FILE echo payload did not match')
      return {
        environmentId,
        targetInstanceId: target.instanceId,
        targetGeneration: target.generation,
        bytesEchoed: total,
        result: 'passed',
      }
    } finally {
      inner.close()
    }
  } finally {
    channel?.close()
    rmSync(tempDir, { recursive: true, force: true })
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [baseUrl, environmentId] = process.argv.slice(2)
  if (!baseUrl || !environmentId || process.argv.length !== 4) {
    console.error('Usage: node scripts/dev/verify/e2e/lib/relay-probe.mjs <baseUrl> <environmentId>')
    process.exitCode = 2
  } else {
    try {
      const { loginStudio } = await import('./http.mjs')
      const cookie = await loginStudio(baseUrl)
      console.log(JSON.stringify(await runRelayProbe({ baseUrl, environmentId, cookie }), null, 2))
    } catch {
      console.error('Relay probe failed (details suppressed)')
      process.exitCode = 1
    }
  }
}
