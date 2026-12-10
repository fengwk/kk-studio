// Shared by the production Studio/Chromium interop and distributed probes.
import { createApplicationEventMuxChannel } from '@/shared/app-events/channel'
import { relayPublicKey } from './relay'
import { MuxSession } from './session'
import { uploadTempFile, type TempFileIntent } from './tempFile'

export async function probeRtc(intent: TempFileIntent & { mode: 'upload' }, mode: 'direct' | 'fallback' | 'wrong-ticket' | 'wrong-relay-ticket' | 'cut-after-open') {
  let answers = 0
  let answerFailures = 0
  let records = 0
  let ticketRequests = 0
  let tickets = 0
  let relayOpens = 0
  let fileUploads = 0
  const targets: Array<{ environmentId: string; instanceId: string; generation: string }> = []
  const originalOpenStream = MuxSession.prototype.openStream
  MuxSession.prototype.openStream = function (type, params: Uint8Array = new Uint8Array(), priority = 1) {
    if (type === 'relay') relayOpens++
    if (type === 'file' && JSON.parse(new TextDecoder().decode(params)).mode === 'upload') fileUploads++
    return originalOpenStream.call(this, type, params, priority)
  }
  const wrongTicket = mode === 'wrong-ticket' || mode === 'wrong-relay-ticket'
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
      if (mode === 'fallback' || mode === 'wrong-relay-ticket') {
        answerFailures++
        throw new Error('forced negotiation failure')
      }
      await super.setRemoteDescription(description)
    }
  }
  let resolve!: (value: string) => void
  let reject!: (reason: unknown) => void
  const outcome = new Promise<string>((yes, no) => { resolve = yes; reject = no })
  const requestId = crypto.randomUUID()
  const url = new URL('/ws/client', location.href)
  url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:'
  const channel = createApplicationEventMuxChannel(url.href, {
    onOpen() {},
    onClose: ({ code }) => {
      if (mode !== 'cut-after-open') reject(new Error(`Studio channel closed (${code})`))
    },
    onProtocolError: () => reject(new Error('Studio protocol error')),
    onMessage(message) {
      if (message.type === 'connected') {
        ticketRequests++
        channel.send({ ...intent, type: 'relay-ticket', requestId, publicKey: relayPublicKey })
      } else if (message.type === 'relay-ticket-result' && message.requestId === requestId) {
        tickets++
        if (!message.issued) return reject(new Error(`Ticket rejected: ${message.status}`))
        const issued = message.issued
        targets.push({
          environmentId: issued.target.environmentId,
          instanceId: issued.target.instanceId,
          generation: issued.target.generation,
        })
        if (wrongTicket) issued.ticket = `${issued.ticket[0] === 'A' ? 'B' : 'A'}${issued.ticket.slice(1)}`
        void channel.openRelay!(issued).then(async ({ session, route }) => {
          try {
            if (route !== (mode === 'fallback' ? 'relay' : 'p2p')) throw new Error('Reported route does not match negotiated carrier')
            if (wrongTicket) throw new Error('Wrong ticket authenticated')
            if (mode === 'cut-after-open') {
              const stream = session.openStream('file', new TextEncoder().encode(JSON.stringify({
                mode: 'upload', operationId: intent.operationId, name: 'cut.txt', mediaType: 'text/plain',
                size: 1, sha256: '00'.repeat(32),
              })), 2)
              const ack = JSON.parse(new TextDecoder().decode(await stream.accepted))
              if (ack.status !== 'SEND') throw new Error('Expected accepted FILE before lease loss')
              channel.close()
              await session.closed
              try {
                await stream.write(Uint8Array.of(1))
              } catch {
                resolve('closed')
                return
              }
              throw new Error('Accepted FILE stayed usable after lease closed')
            }
            const file = new File(['rtc-probe'.repeat(10_000)], 'rtc-probe.txt', { type: 'text/plain' })
            resolve(await uploadTempFile(session, intent.operationId, file))
          } finally {
            session.close()
          }
        }).catch(reject)
      }
    },
  })
  const timeout = setTimeout(() => reject(new Error(`RTC probe timed out (${mode})`)), 25_000)
  try {
    const receipt = await outcome.catch(error => {
      if (!wrongTicket || !(error instanceof Error) || !('code' in error) || error.code !== 7) throw error
      return undefined
    })
    return { receipt, answers, answerFailures, records, ticketRequests, tickets, relayOpens, fileUploads, targets, rejected: receipt === undefined }
  } finally {
    clearTimeout(timeout)
    channel.close()
    globalThis.RTCPeerConnection = NativeRtc
    MuxSession.prototype.openStream = originalOpenStream
  }
}
