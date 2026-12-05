// Bundled only by the production Studio/Chromium interop test.
import { createApplicationEventMuxChannel } from '@/shared/app-events/channel'
import { relayPublicKey } from './relay'
import { uploadTempFile, type TempFileIntent } from './tempFile'

export async function probeRtc(intent: TempFileIntent & { mode: 'upload' }, mode: 'direct' | 'fallback' | 'wrong-ticket' | 'wrong-relay-ticket' | 'cut-after-open') {
  let answers = 0
  let records = 0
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
      if (mode === 'fallback' || mode === 'wrong-relay-ticket') throw new Error('forced negotiation failure')
      await super.setRemoteDescription(description)
    }
  }
  let resolve!: (value: string) => void
  let reject!: (reason: unknown) => void
  const outcome = new Promise<string>((yes, no) => { resolve = yes; reject = no })
  const requestId = crypto.randomUUID()
  const url = new URL('/ws/client', location.href)
  url.protocol = 'ws:'
  const channel = createApplicationEventMuxChannel(url.href, {
    onOpen() {},
    onClose: ({ code }) => {
      if (mode !== 'cut-after-open') reject(new Error(`Studio channel closed (${code})`))
    },
    onProtocolError: () => reject(new Error('Studio protocol error')),
    onMessage(message) {
      if (message.type === 'connected') {
        channel.send({ ...intent, type: 'relay-ticket', requestId, publicKey: relayPublicKey })
      } else if (message.type === 'relay-ticket-result' && message.requestId === requestId) {
        if (!message.issued) return reject(new Error(`Ticket rejected: ${message.status}`))
        const issued = message.issued
        if (wrongTicket) issued.ticket = `${issued.ticket[0] === 'A' ? 'B' : 'A'}${issued.ticket.slice(1)}`
        void channel.openRelay!(issued).then(async session => {
          try {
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
  try {
    try {
      return { receipt: await outcome, answers, records, rejected: false }
    } catch (error) {
      if (!wrongTicket || !(error instanceof Error) || !('code' in error) || error.code !== 7) throw error
      return { answers, records, rejected: true }
    }
  } finally {
    channel.close()
    globalThis.RTCPeerConnection = NativeRtc
  }
}
