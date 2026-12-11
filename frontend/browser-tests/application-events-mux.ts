import { Buffer } from 'node:buffer'
import type { BrowserContext, Page, WebSocketRoute } from '@playwright/test'
import { ErrorCode, MuxError, MuxSession, type MuxIncomingStream } from '../src/platform/mux'

type ApplicationEvent = { type?: string; resource?: unknown; [key: string]: unknown }
type EventHandler = (frame: ApplicationEvent, send: (frame: unknown) => void) => void
type ConnectedIdentity = { eventNodeId: string; connectionId: string }

const DEFAULT_CONNECTED_IDENTITY: ConnectedIdentity = {
  eventNodeId: 'b0000000-0000-4000-8000-000000000001',
  connectionId: 'b0000000-0000-4000-8000-000000000002',
}

const encoder = new TextEncoder()
const decoder = new TextDecoder()

/** Responds to browser Mux events streams while keeping the existing JSON event contract. */
export function createApplicationEventsMuxPeer(
  socket: WebSocketRoute,
  onEvent?: EventHandler,
  connectedIdentity: ConnectedIdentity = DEFAULT_CONNECTED_IDENTITY,
): void {
  let eventsOpened = false
  const session = new MuxSession({
    send: record => socket.send(Buffer.from(record)),
    close: () => socket.close(),
  }, {
    profile: 'plaintext',
    initiator: false,
    onStream(stream) {
      if (stream.type !== 'events' || eventsOpened) {
        stream.reset(ErrorCode.UNSUPPORTED_STREAM_TYPE, 'Unsupported stream')
        return
      }
      eventsOpened = true
      stream.accept()
      const send = (frame: unknown) => {
        const payload = encoder.encode(JSON.stringify(frame))
        const message = new Uint8Array(4 + payload.length)
        new DataView(message.buffer).setUint32(0, payload.length)
        message.set(payload, 4)
        stream.write(message).catch(ignorePeerEnd)
      }
      send({
        type: 'connected',
        ...connectedIdentity,
        heartbeatIntervalMillis: '20000',
      })
      readEvents(stream, frame => {
        if (onEvent) onEvent(frame, send)
        else if (frame.type === 'subscribe') send({ type: 'subscribed', resource: frame.resource, cursor: '0' })
      }).catch(ignorePeerEnd)
    },
  })

  // The page owns the connection: closing its socket ends this peer and its keepalive timers.
  socket.onClose(() => session.close())
  socket.onMessage(raw => {
    if (typeof raw === 'string') {
      session.close()
      return
    }
    session.receive(raw instanceof Uint8Array ? raw : new Uint8Array(raw as ArrayBuffer))
  })
}

/**
 * The fake peer lives only as long as the page connection. A session that ends after the page
 * is gone must not surface in whichever later test shares the Playwright worker; Mux protocol
 * failures are covered by the Mux unit and interop suites, and other errors still fail the test.
 */
function ignorePeerEnd(error: unknown): void {
  if (!(error instanceof MuxError)) throw error
}

export const APPLICATION_EVENTS_WEBSOCKET_URL = /^wss?:\/\/[^/]+\/ws\/client(?:\?[^#]*)?$/

export async function routeApplicationEvents(page: Page | BrowserContext, onEvent?: EventHandler): Promise<void> {
  await page.routeWebSocket(APPLICATION_EVENTS_WEBSOCKET_URL, socket => createApplicationEventsMuxPeer(socket, onEvent))
}

async function readEvents(stream: MuxIncomingStream, onEvent: (frame: ApplicationEvent) => void): Promise<void> {
  let pending = new Uint8Array()
  for await (const chunk of stream) {
    const joined = new Uint8Array(pending.length + chunk.length)
    joined.set(pending)
    joined.set(chunk, pending.length)
    pending = joined
    while (pending.length >= 4) {
      const length = new DataView(pending.buffer, pending.byteOffset, pending.byteLength).getUint32(0)
      if (pending.length < 4 + length) break
      const frame = JSON.parse(decoder.decode(pending.subarray(4, 4 + length))) as ApplicationEvent
      pending = pending.slice(4 + length)
      onEvent(frame)
    }
  }
}
