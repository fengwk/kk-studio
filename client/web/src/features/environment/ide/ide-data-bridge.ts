import type { MuxStream } from '../../../platform/mux'
import type { ConnectionRoute, DaemonTarget } from '../../../platform/mux/daemon-connections'
import { isCanonicalUuid } from '../../../shared/lib/uuid'
import { hasExactKeys, isRecord } from '../../../shared/lib/value'

const CONNECT = 'kk-studio.ide.connect'
const CONNECT_KEYS = ['type', 'viewId', 'bindingEpoch', 'reconnectionToken', 'reconnect']
const MAX_CHUNK = 64 * 1024

/** The pane owns this authorization snapshot; replace it when its binding changes. */
export type IdeDataBinding = Readonly<{
  iframeWindow: Window
  ideOrigin: string
  environmentId: string
  viewId: string
  bindingEpoch: string
  daemonTarget?: DaemonTarget
}>

type OpenStream = (
  binding: IdeDataBinding,
  options: Readonly<{ reconnectionToken: string; reconnect: boolean }>,
  signal: AbortSignal,
) => Promise<MuxStream | Readonly<{ stream: MuxStream; route: 'Relay' | 'P2P' }>>

/** Stop on pane disposal (or proactively on rebind). The getter must return the same
 * snapshot while authorized, and undefined when authorization is unavailable. */
export function startIdeDataBridge(
  target: Pick<Window, 'addEventListener' | 'removeEventListener'>,
  getBinding: () => IdeDataBinding | undefined,
  openStream: OpenStream,
  routes?: Readonly<{
    getRoute: (environmentId: string) => ConnectionRoute
    subscribe: (listener: () => void) => () => void
  }>,
  isBoundFrame?: (source: MessageEventSource | null, origin: string) => boolean,
): () => void {
  const seen = new WeakSet<MessagePort>()
  const active = new Map<string, { binding: IdeDataBinding; finish: () => void; route?: 'Relay' | 'P2P' }>()

  function rejectPorts(ports: readonly MessagePort[]) {
    for (const unused of ports) {
      if (seen.has(unused)) continue
      try {
        unused.postMessage({ type: 'error' })
      } finally {
        unused.close()
      }
    }
  }

  function onConnect(event: MessageEvent<unknown>) {
    const request = event.data
    if (!isRecord(request) || request.type !== CONNECT) return
    const binding = getBinding()
    for (const connection of active.values()) {
      if (connection.binding !== binding) connection.finish()
    }
    if (!binding || event.source !== binding.iframeWindow || event.origin !== binding.ideOrigin) {
      if (!binding && isBoundFrame?.(event.source, event.origin)) {
        rejectPorts(event.ports)
      }
      return
    }

    const [port] = event.ports
    if (event.ports.length !== 1 || seen.has(port) || !hasExactKeys(request, CONNECT_KEYS)
      || request.viewId !== binding.viewId || request.bindingEpoch !== binding.bindingEpoch
      || !isCanonicalUuid(request.reconnectionToken) || typeof request.reconnect !== 'boolean'
      || active.has(request.reconnectionToken)) {
      rejectPorts(event.ports)
      return
    }

    const { reconnectionToken, reconnect } = request
    const abort = new AbortController()
    let stream: MuxStream | undefined
    let streamRoute: 'Relay' | 'P2P' | undefined
    let opened = false
    let writing = false
    let acknowledge: (() => void) | undefined

    function finish(notify = true) {
      if (abort.signal.aborted) return
      active.delete(reconnectionToken)
      abort.abort()
      stream?.reset()
      acknowledge?.()
      acknowledge = undefined
      port.removeEventListener('message', onMessage)
      port.removeEventListener('messageerror', onMessageError)
      port.removeEventListener('close', onPeerClose)
      try {
        if (notify) port.postMessage({ type: opened ? 'close' : 'error' })
      } finally {
        port.close()
      }
    }

    function isCurrent() {
      if (abort.signal.aborted) return false
      if (getBinding() === binding) return true
      finish()
      return false
    }

    function onPeerClose() { finish(false) }
    function onMessageError() { finish() }

    function onMessage(event: MessageEvent<unknown>) {
      if (!isCurrent()) return
      const message = event.data
      if (event.ports.length !== 0) {
        for (const unexpected of event.ports) unexpected.close()
      } else if (isRecord(message)) {
        if (message.type === 'close' && hasExactKeys(message, ['type'])) {
          onPeerClose()
          return
        }
        if (opened && message.type === 'ack' && hasExactKeys(message, ['type']) && acknowledge) {
          const resolve = acknowledge
          acknowledge = undefined
          resolve()
          return
        }
        if (opened && stream && !writing && message.type === 'data' && hasExactKeys(message, ['type', 'bytes'])
          && message.bytes instanceof ArrayBuffer && message.bytes.byteLength > 0 && message.bytes.byteLength <= MAX_CHUNK) {
          writing = true
          void write(stream, message.bytes)
          return
        }
      }
      finish()
    }

    async function write(upstream: MuxStream, bytes: ArrayBuffer) {
      try {
        await upstream.write(new Uint8Array(bytes))
        if (isCurrent()) port.postMessage({ type: 'ack' })
        writing = false
      } catch {
        finish()
      }
    }

    async function run(authorizedBinding: IdeDataBinding) {
      try {
        const openedStream = await openStream(authorizedBinding, { reconnectionToken, reconnect }, abort.signal)
        if ('stream' in openedStream) {
          stream = openedStream.stream
          streamRoute = openedStream.route
        } else {
          stream = openedStream
        }
        if (abort.signal.aborted) {
          stream.reset()
          return
        }
        if (!isCurrent()) return
        if (streamRoute != null && routes != null) {
          const route = routes.getRoute(authorizedBinding.environmentId)
          if ((route === 'Relay' || route === 'P2P') && route !== streamRoute) {
            finish()
            return
          }
        }
        const entry = active.get(reconnectionToken)
        if (entry != null) entry.route = streamRoute
        await stream.accepted
        if (!isCurrent()) return
        port.postMessage({ type: 'open' })
        opened = true
        for await (const chunk of stream) {
          for (let offset = 0; offset < chunk.byteLength; offset += MAX_CHUNK) {
            if (!isCurrent()) return
            // Own the exact bytes: transferring a Mux view's buffer could detach unrelated frames.
            const bytes = new ArrayBuffer(Math.min(MAX_CHUNK, chunk.byteLength - offset))
            new Uint8Array(bytes).set(chunk.subarray(offset, offset + MAX_CHUNK))
            const ack = new Promise<void>((resolve) => { acknowledge = resolve })
            port.postMessage({ type: 'data', bytes }, [bytes])
            await ack
            if (!isCurrent()) return
          }
        }
        finish()
      } catch {
        finish()
      }
    }

    seen.add(port)
    active.set(reconnectionToken, { binding, finish })
    port.addEventListener('message', onMessage)
    port.addEventListener('messageerror', onMessageError)
    port.addEventListener('close', onPeerClose)
    port.start()
    void run(binding)
  }

  function closeActive() {
    for (const connection of active.values()) connection.finish()
  }

  target.addEventListener('message', onConnect)
  // Only close streams with a known route when a stable route switches. Idle/Connecting
  // during the first connection must not abort the new stream that is establishing it.
  const unsubscribeRoutes = routes?.subscribe(() => {
    const binding = getBinding()
    if (binding == null) return
    const route = routes.getRoute(binding.environmentId)
    if (route !== 'Relay' && route !== 'P2P') return
    for (const connection of active.values()) {
      if (connection.route != null && connection.route !== route) connection.finish()
    }
  })
  // End streams on page exit without disabling new requests after a bfcache restore.
  target.addEventListener('pagehide', closeActive)
  return () => {
    target.removeEventListener('message', onConnect)
    target.removeEventListener('pagehide', closeActive)
    unsubscribeRoutes?.()
    closeActive()
  }
}
