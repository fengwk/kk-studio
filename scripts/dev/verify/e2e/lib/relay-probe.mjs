import { execFileSync } from 'node:child_process'
import { existsSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { createHash, randomUUID } from 'node:crypto'

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../../../..')
const frontendRoot = path.join(repoRoot, 'frontend')
const channelEntry = path.join(frontendRoot, 'src/shared/app-events/channel.ts')
const muxEntry = path.join(frontendRoot, 'src/platform/mux/relay.ts')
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
  writeFileSync(entry, `export { createApplicationEventMuxChannel } from ${JSON.stringify(channelEntry)};\nexport { relayPublicKey, openWithRelayRelocation } from ${JSON.stringify(muxEntry)};\n`)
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
 * Runs the production browser Mux / Noise relay against the daemon's Temp upload protocol.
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
  assert(typeof chatSpaceId === 'string'
    && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(chatSpaceId),
    'chatSpaceId must be a UUID')
  assert(typeof cookie === 'string' && cookie.length > 0, 'cookie is required')
  assert(Number.isSafeInteger(timeoutMs) && timeoutMs > 0, 'timeoutMs must be a positive integer')
  assert(beforeRelay === undefined || typeof beforeRelay === 'function', 'beforeRelay must be a function')
  assert(beforeFileWrite === undefined || typeof beforeFileWrite === 'function', 'beforeFileWrite must be a function')

  const tempDir = mkdtempSync(path.join(os.tmpdir(), 'kk-studio-relay-probe-'))
  let channel
  try {
    const { createApplicationEventMuxChannel, relayPublicKey, openWithRelayRelocation } = await loadProductionChannel(tempDir)
    const wsUrl = new URL('/ws/client', base)
    wsUrl.protocol = wsUrl.protocol === 'https:' ? 'wss:' : 'ws:'
    const connected = deferred()
    const channelError = deferred()
    let pending
    const origin = base.origin

    channel = createApplicationEventMuxChannel(wsUrl.href, {
      onOpen() {},
      onMessage(message) {
        if (message.type === 'connected') connected.resolve()
        if (message.type === 'relay-ticket-result' && message.requestId === pending?.requestId) {
          if (message.issued == null) pending.reject(new Error(`relay ticket was not issued (${message.status})`))
          else pending.resolve(message.issued)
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
    const operationId = randomUUID()
    let target
    const targetGenerations = []
    const inner = await openWithRelayRelocation(async () => {
      pending = { ...deferred(), requestId: randomUUID() }
      assert(channel.send({
        type: 'relay-ticket', mode: 'upload', requestId: pending.requestId,
        environmentId, chatSpaceId, publicKey: relayPublicKey, cwd: '/workspace', operationId,
        createRequestHash: createHash('sha256').update(operationId).digest('hex'),
      }), 'could not send relay ticket request')
      const issued = await Promise.race([
        within(pending.promise, 'waiting for relay ticket', timeoutMs), channelError.promise,
      ])
      assert(issued.target?.environmentId === environmentId, 'issued relay target does not match requested environment')
      target = Object.freeze({ ...issued.target })
      targetGenerations.push(target.generation)
      if (beforeRelay && targetGenerations.length === 1) {
        await within(Promise.resolve().then(() => beforeRelay(target)), 'beforeRelay hook', timeoutMs)
      }
      return Promise.race([
        within(channel.openRelay(issued), 'opening authenticated inner Noise relay', timeoutMs), channelError.promise,
      ])
    })
    try {
      const encoder = new TextEncoder()
      const decoder = new TextDecoder()
      const payload = encoder.encode(`kk-studio-cross-node-relay-probe:${operationId}\n`)
      const fileStream = inner.openStream('file', encoder.encode(JSON.stringify({
        mode: 'upload', operationId, name: 'relay-probe.txt', mediaType: 'text/plain', size: payload.length,
        sha256: createHash('sha256').update(payload).digest('hex'),
      })), 2)
      const ack = JSON.parse(decoder.decode(await within(fileStream.accepted, 'opening FILE upload', timeoutMs)))
      assert(ack.status === 'SEND', 'expected a fresh FILE upload')
      if (beforeFileWrite) await within(Promise.resolve().then(() => beforeFileWrite(target)), 'beforeFileWrite hook', timeoutMs)
      await within(fileStream.write(payload), 'writing production FILE echo payload', timeoutMs)
      await within(fileStream.closeWrite(), 'finishing production FILE echo request', timeoutMs)

      const upload = await within((async () => {
        let result = ''
        for await (const chunk of fileStream) {
          result += decoder.decode(chunk, { stream: true })
          assert(result.length <= 1024, 'FILE result is too large')
        }
        return JSON.parse(result + decoder.decode())
      })(), 'reading FILE publication result', timeoutMs)
      assert(upload.status === 'COMPLETE' && typeof upload.receiptId === 'string', 'FILE upload did not publish a receipt')
      return {
        environmentId,
        targetInstanceId: target.instanceId,
        targetGeneration: target.generation,
        targetGenerations,
        receiptId: upload.receiptId,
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
  const [baseUrl, environmentId, chatSpaceId] = process.argv.slice(2)
  if (!baseUrl || !environmentId || !chatSpaceId || process.argv.length !== 5) {
    console.error('Usage: node scripts/dev/verify/e2e/lib/relay-probe.mjs <baseUrl> <environmentId> <chatSpaceId>')
    process.exitCode = 2
  } else {
    try {
      const { loginStudio } = await import('./http.mjs')
      const cookie = await loginStudio(baseUrl)
      console.log(JSON.stringify(await runRelayProbe({ baseUrl, environmentId, chatSpaceId, cookie }), null, 2))
    } catch {
      console.error('Relay probe failed (details suppressed)')
      process.exitCode = 1
    }
  }
}
