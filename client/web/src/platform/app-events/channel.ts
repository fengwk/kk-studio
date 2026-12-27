import { encodeMuxMessage, MuxMessageDecoder, MuxMessageError, muxOverWebSocket } from '@/platform/mux'
import type { MuxSession, MuxStream } from '@/platform/mux'
import { decodeServerMessage, encodeClientMessage } from '@/platform/app-events/protocol'
import type {
  ApplicationEventClientMessage,
  ApplicationEventServerMessage,
} from '@/platform/app-events/protocol'

export interface ApplicationEventChannelHandlers {
  onOpen: () => void
  onMessage: (message: ApplicationEventServerMessage) => void
  onClose: (event: { code: number; reason: string }) => void
  onProtocolError: () => void
}

/** Typed application-message boundary above Mux and the WebSocket carrier. */
export interface ApplicationEventChannel {
  send(message: ApplicationEventClientMessage): boolean
  /** Opens a relay carrier stream over the same physical Mux session as this channel. */
  openRelayStream?(params: Uint8Array, signal?: AbortSignal): Promise<MuxStream>
  close(): void
}

export type ApplicationEventChannelFactory = (
  url: string,
  handlers: ApplicationEventChannelHandlers,
) => ApplicationEventChannel

type SocketFactory = (url: string) => WebSocket
const MAX_INBOUND_BYTES = 16 * 1024 * 1024
const MAX_PENDING_BYTES = 2 * 1024 * 1024
const MAX_PENDING_MESSAGES = 512
const LENGTH_PREFIX_BYTES = 4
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
  const lifetime = new AbortController()

  const notifyClose = (code: number, reason = '') => {
    if (closeNotified) return
    closeNotified = true
    handlers.onClose({ code, reason })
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
        notifyClose(1006, '')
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
      queuedBytes -= bytes.byteLength
      flush()
    }).catch(close)
    return true
  }

  const readStream = async (activeStream: MuxStream, activeSession: MuxSession) => {
    const messages = new MuxMessageDecoder(MAX_INBOUND_BYTES)
    try {
      for await (const chunk of activeStream) {
        if (closed || session !== activeSession) return
        for (const payload of messages.push(chunk)) {
          let message: ApplicationEventServerMessage | null
          try {
            message = decodeServerMessage(decoder.decode(payload))
          } catch {
            return protocolError()
          }
          if (message == null) return protocolError()
          handlers.onMessage(message)
          if (closed) return
        }
      }
      if (closed || session !== activeSession) return
      messages.finish()
      close()
    } catch (error) {
      if (closed || session !== activeSession) return
      if (error instanceof MuxMessageError) protocolError()
      else close()
    }
  }

  socket.onclose = (event) => {
    closed = true
    lifetime.abort()
    writes.length = 0
    session?.close()
    notifyClose(event.code, event.reason)
  }
  socket.onopen = () => {
    if (closed) return
    try {
      session = muxOverWebSocket(socket, { profile: 'plaintext', initiator: true })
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
    openRelayStream(params, signal) {
      if (closed || session == null) return Promise.reject(new Error('application event connection is not open'))
      const abortSignal = signal == null ? lifetime.signal : AbortSignal.any([signal, lifetime.signal])
      try {
        abortSignal.throwIfAborted()
        const relay = session.openStream('relay', params, 1)
        const onAbort = () => relay.reset()
        abortSignal.addEventListener('abort', onAbort, { once: true })
        return relay.accepted.then(() => relay, error => {
          relay.reset()
          throw error
        }).finally(() => abortSignal.removeEventListener('abort', onAbort))
      } catch (error) {
        return Promise.reject(error)
      }
    },
    send(message) {
      if (!opened || closed || stream == null) return false
      // The active write left the array but still occupies a slot and its framed bytes.
      const available = MAX_PENDING_BYTES - queuedBytes - LENGTH_PREFIX_BYTES
      if (writes.length + Number(writing) >= MAX_PENDING_MESSAGES || available <= 0) {
        close()
        return false
      }
      const json = encodeClientMessage(message)
      if (!json.length || json.length > available) {
        close()
        return false
      }
      // UTF-8 needs at most three bytes per UTF-16 code unit.
      const buffer = new Uint8Array(Math.min(available, json.length * 3))
      const { read, written } = encoder.encodeInto(json, buffer)
      if (read !== json.length) {
        close()
        return false
      }
      const frame = encodeMuxMessage(buffer.subarray(0, written), MAX_PENDING_BYTES)
      writes.push(frame)
      queuedBytes += frame.byteLength
      return flush()
    },
    close,
  }
  return channel
}
