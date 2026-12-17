import { decodeServerMessage } from '@/platform/app-events/protocol'
import type {
  ApplicationEventClientMessage,
  ApplicationEventServerMessage,
} from '@/platform/app-events/protocol'
import type {
  ApplicationEventChannel,
  ApplicationEventChannelFactory,
  ApplicationEventChannelHandlers,
} from '@/platform/app-events/channel'

/** Typed application channel fake for resource-manager and connection tests. */
export class FakeApplicationEventChannel implements ApplicationEventChannel {
  readonly url: string
  readonly sent: ApplicationEventClientMessage[] = []
  closed = false
  sendThrows = false
  closeThrows = false
  onSendResponse: ApplicationEventServerMessage | null = null
  onSend: ((message: ApplicationEventClientMessage) => void) | null = null

  constructor(url: string, private readonly handlers: ApplicationEventChannelHandlers) {
    this.url = url
  }

  send(message: ApplicationEventClientMessage): boolean {
    if (this.sendThrows) throw new Error('application event channel send failed')
    if (this.closed) throw new Error('application event channel is closed')
    this.sent.push(message)
    if (this.onSendResponse != null) this.handlers.onMessage({ ...this.onSendResponse })
    this.onSend?.(message)
    return true
  }

  close(): void {
    if (this.closeThrows) throw new Error('application event channel close failed')
    this.closeWith(1000)
  }

  open(): void {
    this.handlers.onOpen()
  }

  fail(): void {
    this.closeWith(1006)
  }

  closeWith(code = 1006, reason = ''): void {
    if (this.closed) return
    this.closed = true
    this.handlers.onClose({ code, reason })
  }

  lateClose(code = 1006, reason = ''): void {
    this.handlers.onClose({ code, reason })
  }

  emitServer(message: ApplicationEventServerMessage): void {
    const decoded = decodeServerMessage(JSON.stringify(message))
    if (decoded == null) this.handlers.onProtocolError()
    else this.handlers.onMessage(decoded)
  }

  emitRawServer(raw: string): void {
    const message = decodeServerMessage(raw)
    if (message == null) this.handlers.onProtocolError()
    else this.handlers.onMessage(message)
  }

  sentMessages(): ApplicationEventClientMessage[] {
    return [...this.sent]
  }
}

/** Collects typed application channels and lets tests drive lifecycle and message delivery. */
export class FakeApplicationEventChannelHarness {
  readonly channels: FakeApplicationEventChannel[] = []
  readonly factory: ApplicationEventChannelFactory = (url, handlers) => {
    const channel = new FakeApplicationEventChannel(url, handlers)
    this.channels.push(channel)
    return channel
  }

  get latest(): FakeApplicationEventChannel | null {
    return this.channels.at(-1) ?? null
  }

  openLatest(): FakeApplicationEventChannel {
    const channel = this.latest
    if (channel == null) throw new Error('no application event channel created yet')
    channel.open()
    return channel
  }
}
