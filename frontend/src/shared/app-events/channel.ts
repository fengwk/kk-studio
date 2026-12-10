import { muxOverWebSocket, openRelay } from '@/platform/mux'
import type { IssuedRelay, MuxSession, MuxStream, OpenedRelay } from '@/platform/mux'
import { decodeServerMessage, encodeClientMessage } from '@/shared/app-events/protocol'
import type {
  ApplicationEventClientMessage,
  ApplicationEventServerMessage,
} from '@/shared/app-events/protocol'

export interface ApplicationEventChannelHandlers {
  onOpen: () => void
  onMessage: (message: ApplicationEventServerMessage) => void
  onClose: (event: { code: number }) => void
  onProtocolError: () => void
}

/** Typed application-message boundary above Mux and the WebSocket carrier. */
export interface ApplicationEventChannel {
  send(message: ApplicationEventClientMessage): boolean
  /** Opens a ticket over the same physical Mux session as this channel. */
  openRelay?(issued: IssuedRelay): Promise<OpenedRelay>
  close(): void
}

export type ApplicationEventChannelFactory = (
  url: string,
  handlers: ApplicationEventChannelHandlers,
) => ApplicationEventChannel

type SocketFactory = (url: string) => WebSocket
const U32_MAX = 0xffff_ffff
const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })

/** Production channel: a plaintext Mux session with exactly one events stream. */
export function createApplicationEventMuxChannel(
  url: string,
  handlers: ApplicationEventChannelHandlers,
  socketFactory: SocketFactory = (target) => new WebSocket(target),
): ApplicationEventChannel {
  const socket = socketFactory(url)
  let session: MuxSession | null = null
  let stream: MuxStream | null = null
  let opened = false
  let closed = false
  let closeNotified = false
  let writing = false
  let queuedBytes = 0
  const writes: Uint8Array[] = []
  const answers = new Map<string, (sdp: string) => void>()
  const lifetime = new AbortController()

  const notifyClose = (code: number) => {
    if (closeNotified) return
    closeNotified = true
    handlers.onClose({ code })
  }

  const close = () => {
    if (closed) return
    closed = true
    lifetime.abort()
    writes.length = 0
    session?.close()
    if (socket.readyState !== WebSocket.CLOSED) {
      try {
        socket.close()
      } catch {
        notifyClose(1006)
      }
    }
  }

  const protocolError = () => {
    if (closed) return
    handlers.onProtocolError()
    close()
  }

  const flush = (): boolean => {
    if (closed || writing || stream == null) return !closed
    const bytes = writes.shift()
    if (bytes == null) return true
    writing = true
    let write: Promise<void>
    try {
      write = stream.write(bytes)
    } catch {
      close()
      return false
    }
    void write.then(() => {
      if (closed) return
      writing = false
      queuedBytes -= bytes.byteLength - 4
      flush()
    }).catch(close)
    return true
  }

  const readStream = async (activeStream: MuxStream, activeSession: MuxSession) => {
    const header = new Uint8Array(4)
    let headerBytes = 0
    let messageLength: number | null = null
    let messageBytes = 0
    let messageParts: Uint8Array[] = []
    let activePart: Uint8Array | null = null
    let activePartBytes = 0
    try {
      for await (const chunk of activeStream) {
        if (closed || session !== activeSession) return
        let offset = 0
        while (offset < chunk.byteLength) {
          if (messageLength == null) {
            const copied = Math.min(4 - headerBytes, chunk.byteLength - offset)
            header.set(chunk.subarray(offset, offset + copied), headerBytes)
            headerBytes += copied
            offset += copied
            if (headerBytes < 4) continue
            messageLength = new DataView(header.buffer).getUint32(0, false)
            if (messageLength === 0) {
              protocolError()
              return
            }
            messageBytes = 0
            messageParts = []
            activePart = new Uint8Array(Math.min(messageLength, 16_384))
            activePartBytes = 0
          }
          while (messageBytes < messageLength && offset < chunk.byteLength) {
            if (activePart == null || activePartBytes === activePart.byteLength) {
              if (activePart != null) messageParts.push(activePart)
              activePart = new Uint8Array(Math.min(messageLength - messageBytes, 16_384))
              activePartBytes = 0
            }
            const copied = Math.min(activePart.byteLength - activePartBytes, chunk.byteLength - offset)
            activePart.set(chunk.subarray(offset, offset + copied), activePartBytes)
            activePartBytes += copied
            messageBytes += copied
            offset += copied
          }
          if (messageBytes === messageLength) {
            if (activePart != null) messageParts.push(activePart.subarray(0, activePartBytes))
            const payload = new Uint8Array(messageLength)
            let payloadOffset = 0
            for (const part of messageParts) {
              payload.set(part, payloadOffset)
              payloadOffset += part.byteLength
            }
            let message: ApplicationEventServerMessage | null
            try {
              message = decodeServerMessage(decoder.decode(payload))
            } catch {
              message = null
            }
            if (message == null) {
              protocolError()
              return
            }
            if (message.type === 'relay-rtc-answer') answers.get(message.ticketRef)?.(message.answer)
            else handlers.onMessage(message)
            headerBytes = 0
            messageLength = null
            messageBytes = 0
            messageParts = []
            activePart = null
            activePartBytes = 0
          }
        }
      }
      if (!closed && session === activeSession) {
        if (headerBytes !== 0 || messageLength != null) protocolError()
        else close()
      }
    } catch {
      if (!closed && session === activeSession) close()
    }
  }

  socket.onclose = (event) => {
    closed = true
    lifetime.abort()
    writes.length = 0
    session?.close()
    notifyClose(event.code)
  }
  socket.onopen = () => {
    if (closed) return
    try {
      session = muxOverWebSocket(socket, { profile: 'plaintext', initiator: true })
      void session.closed.catch(() => {})
      const activeStream = session.openStream('events', new Uint8Array(), 1)
      stream = activeStream
      const activeSession = session
      void activeStream.accepted.then(() => {
        if (closed || session !== activeSession) return
        opened = true
        handlers.onOpen()
        void readStream(activeStream, activeSession)
      }).catch(close)
    } catch {
      close()
    }
  }

  const channel: ApplicationEventChannel = {
    openRelay(issued) {
      if (closed || session == null) return Promise.reject(new Error('application event connection is not open'))
      return openRelay(session, issued, (ticketRef, offer, deadline) => new Promise<string>((resolve, reject) => {
        const signal = AbortSignal.any([deadline, lifetime.signal])
        signal.throwIfAborted()
        if (answers.has(ticketRef)) throw new Error('RTC offer already in progress')
        if (encoder.encode(offer).byteLength > 16384) throw new Error('RTC offer too large')
        const cleanup = () => {
          answers.delete(ticketRef)
          signal.removeEventListener('abort', onAbort)
        }
        const onAbort = () => { cleanup(); reject(signal.reason) }
        signal.addEventListener('abort', onAbort)
        answers.set(ticketRef, (answer) => { cleanup(); resolve(answer) })
        if (!channel.send({ type: 'relay-rtc-offer', ticketRef, offer })) {
          cleanup()
          reject(new Error('RTC signaling channel closed'))
        }
      }))
    },
    send(message) {
      if (!opened || closed || stream == null) return false
      const payload = encoder.encode(encodeClientMessage(message))
      if (payload.byteLength === 0 || payload.byteLength > U32_MAX) {
        close()
        return false
      }
      const framed = new Uint8Array(payload.byteLength + 4)
      new DataView(framed.buffer).setUint32(0, payload.byteLength, false)
      framed.set(payload, 4)
      if (queuedBytes + payload.byteLength > U32_MAX) {
        close()
        return false
      }
      queuedBytes += payload.byteLength
      writes.push(framed)
      return flush()
    },
    close,
  }
  return channel
}
