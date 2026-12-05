const VERSION = 1
const DATA = 0x00
const OPEN = 0x01
const OPEN_ACK = 0x02
const FIN = 0x03
const RST = 0x04
const WINDOW_UPDATE = 0x05
const PING = 0x06
const GOAWAY = 0x07
const STREAM_ID = 1
const MAX_DATA = 16_384

/** Decodes event JSON from a browser Mux WebSocket frame observed by Playwright. */
export class MuxApplicationEventDecoder {
  constructor() {
    this.recordBytes = new Uint8Array()
    this.messageBytes = new Uint8Array()
  }

  push(raw) {
    if (typeof raw === 'string') return []
    const chunk = raw instanceof ArrayBuffer ? new Uint8Array(raw) : new Uint8Array(raw)
    const joined = new Uint8Array(this.recordBytes.length + chunk.length)
    joined.set(this.recordBytes)
    joined.set(chunk, this.recordBytes.length)
    this.recordBytes = joined
    const events = []
    while (this.recordBytes.length >= 2) {
      const length = new DataView(this.recordBytes.buffer, this.recordBytes.byteOffset, this.recordBytes.byteLength).getUint16(0)
      if (this.recordBytes.length < length + 2) break
      const frame = this.recordBytes.subarray(2, length + 2)
      this.recordBytes = this.recordBytes.slice(length + 2)
      if (frame.length < 12 || frame[0] !== VERSION || frame[1] !== DATA || new DataView(frame.buffer, frame.byteOffset, frame.byteLength).getUint32(4) !== STREAM_ID) continue
      const payloadLength = new DataView(frame.buffer, frame.byteOffset, frame.byteLength).getUint32(8)
      const message = frame.subarray(12, 12 + payloadLength)
      const pending = new Uint8Array(this.messageBytes.length + message.length)
      pending.set(this.messageBytes)
      pending.set(message, this.messageBytes.length)
      this.messageBytes = pending
      while (this.messageBytes.length >= 4) {
        const messageLength = new DataView(this.messageBytes.buffer, this.messageBytes.byteOffset, this.messageBytes.byteLength).getUint32(0)
        if (this.messageBytes.length < messageLength + 4) break
        events.push(JSON.parse(new TextDecoder().decode(this.messageBytes.subarray(4, messageLength + 4))))
        this.messageBytes = this.messageBytes.slice(messageLength + 4)
      }
    }
    return events
  }
}

/** Presents the application JSON stream as a WebSocket-like EventTarget to E2E cases. */
export class MuxEventSocket {
  constructor(socket) {
    this.socket = socket
    this.listeners = new Map()
    this.pending = new Uint8Array()
    this.messageBytes = new Uint8Array()
    this.outgoingWindow = 262_144
    this.connectionWindow = 1_048_576
    this.outgoing = []
    this.closeEmitted = false
    this.readyState = 0
    socket.binaryType = 'arraybuffer'
    socket.addEventListener('open', () => {
      this.sendFrame(OPEN, STREAM_ID, Uint8Array.of(6, 101, 118, 101, 110, 116, 115), 1)
    })
    socket.addEventListener('message', event => this.receive(event.data))
    socket.addEventListener('error', event => this.emit('error', event))
    socket.addEventListener('close', event => this.emitClose(event))
  }

  addEventListener(type, listener) {
    if (!this.listeners.has(type)) this.listeners.set(type, new Set())
    this.listeners.get(type).add(listener)
  }

  removeEventListener(type, listener) {
    this.listeners.get(type)?.delete(listener)
  }

  send(message) {
    if (this.readyState !== 1) throw new Error('events stream is not open')
    const payload = new TextEncoder().encode(String(message))
    const framed = new Uint8Array(4 + payload.length)
    new DataView(framed.buffer).setUint32(0, payload.length)
    framed.set(payload, 4)
    for (let offset = 0; offset < framed.length; offset += MAX_DATA) {
      this.outgoing.push(framed.slice(offset, Math.min(offset + MAX_DATA, framed.length)))
    }
    this.pump()
  }

  close(code = 1000, reason = '') {
    this.readyState = 3
    this.socket.close(code, reason)
  }

  receive(value) {
    const chunk = value instanceof ArrayBuffer
      ? new Uint8Array(value)
      : value instanceof Uint8Array ? value : new Uint8Array(value)
    const joined = new Uint8Array(this.pending.length + chunk.length)
    joined.set(this.pending)
    joined.set(chunk, this.pending.length)
    this.pending = joined
    while (this.pending.length >= 2) {
      const length = new DataView(this.pending.buffer, this.pending.byteOffset, this.pending.byteLength).getUint16(0)
      if (this.pending.length < length + 2) return
      this.receiveFrame(this.pending.subarray(2, length + 2))
      this.pending = this.pending.slice(length + 2)
    }
  }

  receiveFrame(bytes) {
    if (bytes.length < 12 || bytes[0] !== VERSION) throw new Error('invalid Mux frame from Studio')
    const type = bytes[1]
    const streamId = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength).getUint32(4)
    const length = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength).getUint32(8)
    if (bytes.length !== 12 + length) throw new Error('invalid Mux frame length from Studio')
    const payload = bytes.subarray(12)
    if (type === OPEN_ACK && streamId === STREAM_ID) {
      this.readyState = 1
      this.emit('open', {})
      this.pump()
    } else if (type === DATA && streamId === STREAM_ID) {
      this.receiveData(payload)
      this.sendWindowUpdate(streamId, payload.length)
      this.sendWindowUpdate(0, payload.length)
    } else if (type === WINDOW_UPDATE) {
      const increment = new DataView(payload.buffer, payload.byteOffset, payload.byteLength).getUint32(0)
      if (streamId === STREAM_ID) this.outgoingWindow += increment
      else if (streamId === 0) this.connectionWindow += increment
      this.pump()
    } else if (type === FIN && streamId === STREAM_ID) {
      this.emitClose({ code: 1000, reason: '' })
      this.socket.close()
    } else if (type === PING && bytes[2] === 0) {
      this.sendFrame(PING, 0, payload, 0, 1)
    } else if (type === RST || type === GOAWAY) {
      this.emitClose({ code: 1006, reason: 'Mux stream closed' })
      this.socket.close()
    }
  }

  receiveData(payload) {
    const joined = new Uint8Array(this.messageBytes.length + payload.length)
    joined.set(this.messageBytes)
    joined.set(payload, this.messageBytes.length)
    this.messageBytes = joined
    while (this.messageBytes.length >= 4) {
      const length = new DataView(this.messageBytes.buffer, this.messageBytes.byteOffset, this.messageBytes.byteLength).getUint32(0)
      if (this.messageBytes.length < length + 4) return
      const text = new TextDecoder().decode(this.messageBytes.subarray(4, length + 4))
      this.messageBytes = this.messageBytes.slice(length + 4)
      this.emit('message', { data: text })
    }
  }

  pump() {
    while (this.readyState === 1 && this.outgoing.length > 0) {
      const credit = Math.min(this.outgoingWindow, this.connectionWindow, MAX_DATA)
      if (credit <= 0) return
      const pending = this.outgoing[0]
      const size = Math.min(credit, pending.length)
      const payload = pending.subarray(0, size)
      if (size === pending.length) this.outgoing.shift()
      else this.outgoing[0] = pending.subarray(size)
      this.outgoingWindow -= size
      this.connectionWindow -= size
      this.sendFrame(DATA, STREAM_ID, payload, 1)
    }
  }

  emitClose(event) {
    this.readyState = 3
    this.outgoing.length = 0
    if (this.closeEmitted) return
    this.closeEmitted = true
    this.emit('close', event)
  }

  sendWindowUpdate(streamId, increment) {
    if (increment === 0) return
    const payload = new Uint8Array(4)
    new DataView(payload.buffer).setUint32(0, increment)
    this.sendFrame(WINDOW_UPDATE, streamId, payload)
  }

  sendFrame(type, streamId, payload = new Uint8Array(), priority = 0, flags = 0) {
    const frame = new Uint8Array(14 + payload.length)
    const view = new DataView(frame.buffer)
    view.setUint16(0, 12 + payload.length)
    frame[2] = VERSION
    frame[3] = type
    frame[4] = flags
    frame[5] = priority
    view.setUint32(6, streamId)
    view.setUint32(10, payload.length)
    frame.set(payload, 14)
    this.socket.send(frame)
  }

  emit(type, event) {
    for (const listener of this.listeners.get(type) ?? []) listener(event)
  }
}
