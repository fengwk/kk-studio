import { MuxSession } from './session'
import type { MuxSessionOptions } from './session'
import { openRelay, relayPublicKey } from './relay'

export { ErrorCode } from './frame'
export { MuxError, MuxSession } from './session'
export type { MuxClock, MuxIncomingStream, MuxSessionOptions, MuxStream, MuxTransport } from './session'
export { openRelay, relayPublicKey }
export type { IssuedRelay, OpenedRelay } from './relay'

/** Takes ownership of an open WebSocket used exclusively for Mux records. */
export function muxOverWebSocket(socket: WebSocket, options: MuxSessionOptions): MuxSession {
  if (socket.readyState !== WebSocket.OPEN || socket.bufferedAmount !== 0) {
    throw new Error('Mux requires an open, idle WebSocket')
  }
  socket.binaryType = 'arraybuffer'
  let stopDrain: (() => void) | undefined
  const session = new MuxSession({
    send(record) {
      if (socket.readyState !== WebSocket.OPEN) throw new Error('WebSocket closed')
      socket.send(record)
      if (socket.bufferedAmount === 0) return
      // WebSocket has no drain event. Keep at most one Mux record in its send buffer.
      return new Promise<void>(resolve => {
        let timer: ReturnType<typeof setTimeout>
        const poll = () => {
          if (socket.bufferedAmount === 0 || socket.readyState !== WebSocket.OPEN) stopDrain?.()
          else timer = setTimeout(poll, 10)
        }
        stopDrain = () => {
          clearTimeout(timer)
          stopDrain = undefined
          resolve()
        }
        timer = setTimeout(poll, 10)
      })
    },
    close() {
      socket.removeEventListener('message', receive)
      socket.removeEventListener('error', close)
      socket.removeEventListener('close', close)
      stopDrain?.()
      socket.close()
    },
  }, options)
  const receive = (event: MessageEvent) => {
    if (event.data instanceof ArrayBuffer) session.receive(new Uint8Array(event.data))
    else session.close()
  }
  const close = () => session.close()
  socket.addEventListener('message', receive)
  socket.addEventListener('error', close)
  socket.addEventListener('close', close)
  return session
}
