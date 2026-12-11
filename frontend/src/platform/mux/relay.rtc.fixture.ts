// Shared by the production Studio/Chromium interop and distributed probes.
import manifest from '../../../package.json'
import { createApplicationEventUrl } from '@/shared/app-events/connection'
import { createApplicationEventMuxChannel } from '@/shared/app-events/channel'
import { ApplicationEventManager } from '@/shared/app-events/manager'
import { DaemonConnections, type DaemonTarget } from './daemon-connections'
import { relayPublicKey } from './relay'
import { uploadTempFile, type TempFileIntent } from './tempFile'

export async function probeRtc(intent: TempFileIntent & { mode: 'upload' }, mode: 'direct' | 'fallback') {
  let answers = 0
  let answerFailures = 0
  let records = 0
  const peerGrants: DaemonTarget[] = []
  const manager = new ApplicationEventManager({
    url: createApplicationEventUrl(manifest.version),
    channelFactory: (url, handlers) => createApplicationEventMuxChannel(url, handlers),
  })
  const connections = new DaemonConnections()
  const NativeRtc = RTCPeerConnection
  globalThis.RTCPeerConnection = class extends NativeRtc {
    override createDataChannel(label: string, options?: RTCDataChannelInit) {
      const channel = super.createDataChannel(label, options)
      const send = channel.send.bind(channel) as (bytes: unknown) => void
      channel.send = (bytes: unknown) => { records++; send(bytes) }
      return channel
    }
    override async setRemoteDescription(description: RTCSessionDescriptionInit) {
      answers++
      if (mode === 'fallback') {
        answerFailures++
        throw new Error('forced P2P negotiation failure')
      }
      await super.setRemoteDescription(description)
    }
  }
  const exchangeP2pOffer = manager.exchangeP2pOffer.bind(manager)
  manager.exchangeP2pOffer = (target, offer, signal) => exchangeP2pOffer(target, offer, signal).then(answer => {
    peerGrants.push(target)
    return answer
  })
  let connectedResolve!: () => void
  let connectedReject!: (error: Error) => void
  const connected = new Promise<void>((resolve, reject) => {
    connectedResolve = resolve
    connectedReject = reject
  })
  const unsub = manager.subscribeIdentity(identity => {
    if (identity != null) connectedResolve()
  })
  const timeout = setTimeout(() => connectedReject(new Error('Studio connection timed out')), 25_000)
  const open = async (transferIntent: TempFileIntent & { mode: 'upload' }, observeUpgrade = false) => {
    const target = await manager.requestFileGrant(transferIntent)
    if (!target.p2p) throw new Error('File grant did not include P2P peer configuration')
    const stopMaintaining = manager.maintainFileGrant(transferIntent)
    try {
      const result = await uploadTempFile({
        openStream: async (type, params, priority, signal) => {
          const opened = await connections.openStream(target, type, params, priority, signal, manager)
          if (observeUpgrade) {
            const closeWrite = opened.stream.closeWrite.bind(opened.stream)
            opened.stream.closeWrite = async () => {
              // Keep the original transfer active while the background upgrade runs.
              while (mode === 'direct' ? connections.getRoute(target.environmentId) !== 'P2P' : answerFailures === 0) {
                signal?.throwIfAborted()
                await new Promise(resolve => setTimeout(resolve, 50))
              }
              await closeWrite()
            }
          }
          return opened
        },
      }, transferIntent.operationId,
      new File(['rtc-probe'.repeat(10_000)], 'rtc-probe.txt', { type: 'text/plain' }), undefined,
      AbortSignal.timeout(20_000))
      return { result, target }
    } finally {
      stopMaintaining()
    }
  }
  try {
    manager.connect()
    await connected
    const first = await open(intent, true)
    if (first.result.route !== 'Relay') throw new Error(`Expected relay-first transfer, got ${first.result.route}`)
    const secondIntent = { ...intent, operationId: crypto.randomUUID() }
    const second = await open(secondIntent)
    const route = second.result.route
    if (mode === 'direct' && route !== 'P2P') throw new Error(`Expected P2P transfer, got ${route}`)
    if (mode === 'fallback' && route !== 'Relay') throw new Error(`Expected relay fallback, got ${route}`)
    const target = first.target
    if (peerGrants.length === 0) throw new Error('No P2P peer grant was issued')
    if (peerGrants.some(peer => peer.environmentId !== target.environmentId ||
      peer.daemonInstanceId !== target.daemonInstanceId || peer.daemonPublicKey !== target.daemonPublicKey)) {
      throw new Error('P2P peer grant does not match the file grant target')
    }
    return {
      firstRoute: first.result.route,
      route,
      receipt: second.result.receiptId,
      answers,
      answerFailures,
      records,
      publicKey: relayPublicKey,
      target,
      peerGrants,
    }
  } finally {
    clearTimeout(timeout)
    unsub()
    manager.disconnect()
    globalThis.RTCPeerConnection = NativeRtc
  }
}
