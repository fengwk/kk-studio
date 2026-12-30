// Shared by the production Studio/Chromium interop and distributed probes.
import manifest from '../../package.json'
import { createApplicationEventUrl } from '@/platform/app-events/connection'
import { createApplicationEventMuxChannel } from '@/platform/app-events/channel'
import { ApplicationEventManager } from '@/platform/app-events/manager'
import { DaemonConnections, RegrantRequiredError, type DaemonTarget } from '@/platform/mux/daemon-connections'
import { ErrorCode } from '@/platform/mux/frame'
import { MuxError } from '@/platform/mux/session'
import { relayPublicKey } from '@/platform/mux/relay'
import { uploadTempFile } from '@/platform/mux/tempFile'
import type { FileGrantIntent } from '@/platform/app-events/protocol'

type UploadIntent = Extract<FileGrantIntent, { mode: 'upload' }>

export type RtcProbeMode = 'direct' | 'fallback' | 'cut-after-accepted' | 'target-change'
type OperationRole = 'warmup' | 'measured' | 'stale' | 'fresh'
type IceAddressFamily = 'IPv4' | 'IPv6' | 'unknown'

function isIpv4Address(value: string) {
  const octets = value.split('.')
  return octets.length === 4 && octets.every(octet => /^\d{1,3}$/.test(octet) && Number(octet) <= 255)
}

function isIpv4AddressLiteral(hostname: string) {
  if (isIpv4Address(hostname)) return true
  try {
    return isIpv4Address(new URL(`http://${hostname}`).hostname)
  } catch {
    return false
  }
}

function iceAddressFamily(address: string | null): IceAddressFamily {
  if (!address) return 'unknown'
  if (address.includes(':') && /^[\da-f:]+$/i.test(address)) return 'IPv6'
  if (isIpv4Address(address)) return 'IPv4'
  return 'unknown'
}

function safeIceUrl(url: string) {
  const match = /^(stun|stuns|turn|turns):(?:\/\/)?([^/?#]*)/i.exec(url)
  if (!match) return null
  const scheme = match[1].toLowerCase()
  const authority = match[2].slice(match[2].lastIndexOf('@') + 1)
  if (authority.startsWith('[')) return `${scheme}:<redacted>`
  const hostAndPort = /^([^:]+)(:\d+)?$/.exec(authority)
  if (!hostAndPort) return `${scheme}:<redacted>`
  const [, hostname, port = ''] = hostAndPort
  const isHostname = /^(?=.{1,253}$)(?:[a-z\d](?:[a-z\d-]{0,61}[a-z\d])?)(?:\.(?:[a-z\d](?:[a-z\d-]{0,61}[a-z\d])?))+$/i.test(hostname)
  if (!isHostname || isIpv4AddressLiteral(hostname)) return `${scheme}:<redacted>`
  return `${scheme}:${hostname}${port}`
}
type OperationResult = {
  operationId: string
  role: OperationRole
  fileGrants: number
  grantResults: number
  fileOpens: number
  acceptedOpens: number
  results: number
  bytesSubmitted: number
  route: string | null
  receipt: string | null
  error: string | null
}

function deferred<T = void>() {
  let resolve!: (value: T) => void
  let reject!: (error: unknown) => void
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

function uploadIntent(intent: UploadIntent, operationId: string): UploadIntent {
  return intent.sessionId
    ? {
        mode: 'upload', chatSpaceId: intent.chatSpaceId, environmentId: intent.environmentId,
        cwd: intent.cwd, sessionId: intent.sessionId, threadId: intent.threadId, operationId,
      }
    : {
        mode: 'upload', chatSpaceId: intent.chatSpaceId, environmentId: intent.environmentId,
        cwd: intent.cwd, createKey: crypto.randomUUID(), operationId,
      }
}

export async function probeRtc(intent: UploadIntent, mode: RtcProbeMode) {
  const startedAt = performance.now()
  let answers = 0
  let answerFailures = 0
  let records = 0
  type RtcDiagnostics = {
    iceGatheringState: RTCIceGatheringState
    iceConnectionState: RTCIceConnectionState
    connectionState: RTCPeerConnectionState
    candidateTypes: string[]
    iceCandidates: { type: string; elapsedMs: number; family: IceAddressFamily }[]
    iceCandidateErrors: { elapsedMs: number; url: string | null; family: IceAddressFamily; errorCode: number }[]
    signalingSent: boolean
    signalingAnswered: boolean
    signalingRejected: boolean
  }
  const rtcDiagnostics: RtcDiagnostics[] = []
  const diagnosticDetails = () => JSON.stringify(rtcDiagnostics)
  const operations = new Map<string, OperationResult>()
  const requests = new Map<string, OperationResult>()
  const operation = (transferIntent: UploadIntent, role: OperationRole) => {
    const current = operations.get(transferIntent.operationId)
    if (current) return current
    const result: OperationResult = {
      operationId: transferIntent.operationId, role,
      fileGrants: 0, grantResults: 0, fileOpens: 0, acceptedOpens: 0, results: 0, bytesSubmitted: 0,
      route: null, receipt: null, error: null,
    }
    operations.set(result.operationId, result)
    return result
  }
  const manager = new ApplicationEventManager({
    url: createApplicationEventUrl(manifest.version),
    channelFactory: (url, handlers) => {
      const channel = createApplicationEventMuxChannel(url, {
        ...handlers,
        onMessage(message) {
          if (message.type === 'file-grant-result') {
            const stats = requests.get(message.requestId)
            if (stats) stats.grantResults++
          }
          handlers.onMessage(message)
        },
      })
      const send = channel.send.bind(channel)
      channel.send = message => {
        const sent = send(message)
        if (sent && message.type === 'p2p-offer') {
          const diagnostic = rtcDiagnostics.at(-1)
          if (diagnostic) diagnostic.signalingSent = true
        }
        if (sent && message.type === 'file-grant' && message.mode === 'upload') {
          const known = operations.get(message.operationId)
          const role = known?.role ?? (message.operationId === intent.operationId ? 'measured' : 'fresh')
          const stats = operation(message, role)
          stats.fileGrants++
          requests.set(message.requestId, stats)
        }
        return sent
      }
      return channel
    },
  })
  const connections = new DaemonConnections()
  const NativeRtc = RTCPeerConnection
  globalThis.RTCPeerConnection = class extends NativeRtc {
    constructor(...args: ConstructorParameters<typeof RTCPeerConnection>) {
      super(...args)
      const diagnostic: RtcDiagnostics = {
        iceGatheringState: this.iceGatheringState,
        iceConnectionState: this.iceConnectionState,
        connectionState: this.connectionState,
        candidateTypes: [],
        iceCandidates: [],
        iceCandidateErrors: [],
        signalingSent: false,
        signalingAnswered: false,
        signalingRejected: false,
      }
      rtcDiagnostics.push(diagnostic)
      this.addEventListener('icegatheringstatechange', () => { diagnostic.iceGatheringState = this.iceGatheringState })
      this.addEventListener('iceconnectionstatechange', () => { diagnostic.iceConnectionState = this.iceConnectionState })
      this.addEventListener('connectionstatechange', () => { diagnostic.connectionState = this.connectionState })
      this.addEventListener('icecandidate', event => {
        const candidate = event.candidate
        const type = candidate?.type
        if (candidate && type) {
          if (!diagnostic.candidateTypes.includes(type)) diagnostic.candidateTypes.push(type)
          diagnostic.iceCandidates.push({
            type,
            elapsedMs: Math.round(performance.now() - startedAt),
            family: iceAddressFamily(candidate.address),
          })
        }
      })
      this.addEventListener('icecandidateerror', event => {
        diagnostic.iceCandidateErrors.push({
          elapsedMs: Math.round(performance.now() - startedAt),
          url: safeIceUrl(event.url),
          family: iceAddressFamily(event.address),
          errorCode: event.errorCode,
        })
      })
      this.diagnostic = diagnostic
    }
    private readonly diagnostic: RtcDiagnostics
    override createDataChannel(label: string, options?: RTCDataChannelInit) {
      const channel = super.createDataChannel(label, options)
      const send = channel.send.bind(channel) as (bytes: unknown) => void
      channel.send = (bytes: unknown) => { records++; send(bytes) }
      return channel
    }
    override async setRemoteDescription(description: RTCSessionDescriptionInit) {
      answers++
      try {
        if (mode === 'fallback') {
          answerFailures++
          throw new Error('forced P2P negotiation failure')
        }
        await super.setRemoteDescription(description)
      } catch (error) {
        this.diagnostic.signalingRejected = true
        throw error
      }
    }
  }
  const peerGrants: DaemonTarget[] = []
  const exchangeP2pOffer = manager.exchangeP2pOffer.bind(manager)
  manager.exchangeP2pOffer = async (target, offer, signal) => {
    const diagnostic = rtcDiagnostics.at(-1)
    try {
      const answer = await exchangeP2pOffer(target, offer, signal)
      peerGrants.push(target)
      if (diagnostic) diagnostic.signalingAnswered = true
      return answer
    } catch (error) {
      if (diagnostic) diagnostic.signalingRejected = true
      throw error
    }
  }
  const connected = deferred()
  const unsub = manager.subscribeIdentity(identity => {
    if (identity != null) connected.resolve()
  })
  const connectTimeout = setTimeout(() => connected.reject(new Error('Studio connection timed out')), 25_000)
  const cutAccepted = deferred()
  const warmupAccepted = deferred()
  const allowWarmupWrite = deferred()
  const measuredAccepted = deferred()
  let warmupTask: Promise<{ receiptId: string; route: string }> | undefined

  const performUpload = async (
    target: DaemonTarget,
    transferIntent: UploadIntent,
    role: OperationRole,
  ) => {
    const stats = operation(transferIntent, role)
    const file = new File([`${role}:${transferIntent.operationId}:` + 'rtc-probe'.repeat(10_000)],
      `rtc-probe-${transferIntent.operationId}.txt`, { type: 'text/plain' })
    try {
      const transfer = await uploadTempFile({
        openStream: async (type, params, priority, signal) => {
          const opened = await connections.openStream(target, type, params, priority, signal, manager)
          if (type === 'file') {
            stats.fileOpens++
            stats.route = opened.route
            if (mode === 'fallback') {
              const closeWrite = opened.stream.closeWrite.bind(opened.stream)
              opened.stream.closeWrite = async () => {
                while (answerFailures === 0) {
                  signal?.throwIfAborted()
                  await new Promise(resolve => setTimeout(resolve, 50))
                }
                await closeWrite()
              }
            }
            const write = opened.stream.write.bind(opened.stream)
            opened.stream.write = async bytes => {
              if (role === 'warmup') await allowWarmupWrite.promise
              await write(bytes)
              stats.bytesSubmitted += bytes.byteLength
            }
            if (role === 'warmup') {
              void opened.stream.accepted.then(() => {
                stats.acceptedOpens++
                warmupAccepted.resolve()
              }, error => warmupAccepted.reject(error))
            }
            if (role === 'measured' && mode === 'direct') {
              void opened.stream.accepted.then(() => {
                stats.acceptedOpens++
                measuredAccepted.resolve()
              }, error => measuredAccepted.reject(error))
            }
            if (mode === 'cut-after-accepted' && role === 'measured') {
              void opened.stream.accepted.then(() => {
                stats.acceptedOpens++
                cutAccepted.resolve()
                manager.disconnect()
              }, error => cutAccepted.reject(error))
            }
            if (role === 'measured' && mode !== 'direct' && mode !== 'cut-after-accepted') {
              void opened.stream.accepted.then(() => { stats.acceptedOpens++ }, () => {})
            }
            if (role === 'fresh' || role === 'stale') {
              void opened.stream.accepted.then(() => { stats.acceptedOpens++ }, () => {})
            }
          }
          return opened
        },
      }, transferIntent.operationId, file, undefined, AbortSignal.timeout(25_000))
      stats.results++
      stats.receipt = transfer.receiptId
      stats.route = transfer.route
      return transfer
    } catch (error) {
      stats.error = error instanceof Error ? error.message : String(error)
      if (role === 'warmup' || (role === 'measured' && mode !== 'cut-after-accepted')) {
        throw new Error(`${role} upload failed: ${stats.error}; route=${stats.route}; accepted=${stats.acceptedOpens}; ` +
          `bytes=${stats.bytesSubmitted}; P2P diagnostics=${diagnosticDetails()}`, { cause: error })
      }
      throw error
    }
  }

  try {
    manager.connect()
    await connected.promise

    let target: DaemonTarget | undefined
    let originalTarget: DaemonTarget | undefined
    let warmup: OperationResult | null = null
    let measured: OperationResult | null = null
    let stale: OperationResult | null = null
    let fresh: OperationResult | null = null
    let staleTargetChanged = false
    const transferIntent = intent

    if (mode === 'direct') {
      const warmupIntent = uploadIntent(intent, crypto.randomUUID())
      const warmupStats = operation(warmupIntent, 'warmup')
      const warmupTarget = await manager.requestFileGrant(warmupIntent)
      warmupTask = performUpload(warmupTarget, warmupIntent, 'warmup')
      void warmupTask.catch(error => warmupAccepted.reject(error))
      await warmupAccepted.promise
      const upgradeDeadline = Date.now() + 25_000
      while (connections.getRoute(warmupTarget.environmentId) !== 'P2P' && Date.now() < upgradeDeadline) {
        await new Promise(resolve => setTimeout(resolve, 50))
      }
      if (connections.getRoute(warmupTarget.environmentId) !== 'P2P') {
        throw new Error(`warm-up operation did not establish P2P before the deadline; P2P diagnostics=${diagnosticDetails()}`)
      }

      target = await manager.requestFileGrant(transferIntent)
      originalTarget = target
      if (target.daemonInstanceId !== warmupTarget.daemonInstanceId) {
        throw new Error('warm-up and measured grants selected different Daemon instances')
      }
      const measuredPromise = performUpload(target, transferIntent, 'measured')
      void measuredPromise.catch(error => measuredAccepted.reject(error))
      await measuredAccepted.promise
      const transfer = await measuredPromise
      allowWarmupWrite.resolve()
      await warmupTask
      measured = operation(transferIntent, 'measured')
      warmup = warmupStats
      if (transfer.route !== 'P2P') throw new Error(`measured upload did not use P2P: ${transfer.route}`)
    } else {
      const role: OperationRole = mode === 'target-change' ? 'stale' : 'measured'
      const stats = operation(transferIntent, role)
      target = await manager.requestFileGrant(transferIntent)
      originalTarget = target
      if (!target.p2p) throw new Error('File grant did not include P2P peer configuration')
      if (mode === 'target-change') {
        const hook = (globalThis as typeof globalThis & {
          beforeDistributedFileOpen?: (target: DaemonTarget) => Promise<void>
        }).beforeDistributedFileOpen
        if (!hook) throw new Error('target-change requires a browser file-open barrier')
        await hook(target)
        try {
          await performUpload(target, transferIntent, 'stale')
          throw new Error('stale target unexpectedly accepted the original upload')
        } catch (error) {
          if (error instanceof Error && error.message === 'stale target unexpectedly accepted the original upload') throw error
          stats.error = error instanceof Error ? error.message : String(error)
          const cause = error instanceof RegrantRequiredError ? error.cause : undefined
          staleTargetChanged = cause instanceof MuxError && cause.code === ErrorCode.REFUSED_STREAM
            && cause.message === 'TARGET_CHANGED'
          if (!staleTargetChanged) {
            throw new Error(`stale target failed without TARGET_CHANGED: ${stats.error}`, { cause: error })
          }
        }
        stale = stats
        const freshIntent = uploadIntent(intent, crypto.randomUUID())
        const freshTarget = await manager.requestFileGrant(freshIntent)
        const freshTransfer = await performUpload(freshTarget, freshIntent, 'fresh')
        target = freshTarget
        fresh = operation(freshIntent, 'fresh')
        if (freshTransfer.receiptId == null) throw new Error('fresh operation did not publish a receipt')
      } else {
        let transfer: { receiptId: string; route: string } | undefined
        try {
          transfer = await performUpload(target, transferIntent, 'measured')
        } catch (error) {
          if (mode !== 'cut-after-accepted') throw error
        }
        measured = stats
        if (mode === 'fallback' && (answers !== 1 || answerFailures !== 1)) {
          throw new Error(`fallback expected exactly one failed answer, got ${answers} answers / ${answerFailures} failures`)
        }
        if (mode === 'cut-after-accepted') {
          if (stats.acceptedOpens !== 1) throw new Error(`cut transfer did not receive one FILE acceptance: ${JSON.stringify(stats)}`)
          await cutAccepted.promise
          if (stats.fileOpens !== 1 || stats.bytesSubmitted !== 0 || stats.results !== 0 || stats.error == null) {
            throw new Error(`cut transfer was not interrupted before writes: ${JSON.stringify(stats)}`)
          }
          if (transfer?.receiptId) throw new Error('cut transfer unexpectedly returned a receipt')
          const alert = document.createElement('p')
          alert.setAttribute('role', 'alert')
          alert.textContent = stats.error
          document.body.append(alert)
        }
      }
    }

    if (peerGrants.some(peer => peer.environmentId !== target?.environmentId ||
      peer.daemonInstanceId !== target?.daemonInstanceId || peer.daemonPublicKey !== target?.daemonPublicKey)) {
      throw new Error('P2P peer grant does not match the file grant target')
    }
    const allOperations = [...operations.values()]
    return {
      firstRoute: warmup?.route ?? measured?.route ?? null,
      route: measured?.route ?? fresh?.route ?? null,
      receipt: measured?.receipt ?? fresh?.receipt ?? null,
      error: measured?.error ?? stale?.error ?? null,
      answers,
      answerFailures,
      records,
      fileGrants: allOperations.reduce((sum, item) => sum + item.fileGrants, 0),
      fileOpens: allOperations.reduce((sum, item) => sum + item.fileOpens, 0),
      results: allOperations.reduce((sum, item) => sum + item.results, 0),
      operations: allOperations,
      warmup,
      measured,
      stale,
      fresh,
      staleTargetChanged,
      publicKey: relayPublicKey,
      target,
      originalTarget,
      peerGrants,
    }
  } finally {
    connections.closeAll()
    manager.disconnect()
    allowWarmupWrite.resolve()
    void warmupTask?.catch(() => {})
    clearTimeout(connectTimeout)
    unsub()
    globalThis.RTCPeerConnection = NativeRtc
  }
}
