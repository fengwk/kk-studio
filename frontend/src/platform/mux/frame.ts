export enum FrameType {
  DATA = 0x00,
  OPEN = 0x01,
  OPEN_ACK = 0x02,
  FIN = 0x03,
  RST = 0x04,
  WINDOW_UPDATE = 0x05,
  PING = 0x06,
  GOAWAY = 0x07,
  AUTH = 0x08,
  AUTH_ACK = 0x09,
}

export enum ErrorCode {
  NO_ERROR = 0,
  PROTOCOL_ERROR = 1,
  INTERNAL_ERROR = 2,
  FLOW_CONTROL_ERROR = 3,
  STREAM_CLOSED = 4,
  REFUSED_STREAM = 5,
  CANCEL = 6,
  UNAUTHORIZED = 7,
  UNSUPPORTED_STREAM_TYPE = 8,
  TOO_MANY_STREAMS = 9,
  TIMEOUT = 10,
  UNAVAILABLE = 11,
}

export interface Frame {
  type: FrameType
  flags: number
  priority: number
  streamId: number
  payload: Uint8Array
}

export class MuxProtocolError extends Error {
  readonly code = ErrorCode.PROTOCOL_ERROR

  constructor(message: string) {
    super(message)
    this.name = 'MuxProtocolError'
  }
}

export const FRAME_HEADER_SIZE = 12
export const RECORD_HEADER_SIZE = 2
export const MAX_RECORD_BODY_SIZE = 0xffff
export const MAX_DATA_PAYLOAD_SIZE = 16_384
export const BATCH_CREDIT_FLAG = 0x01
const MAX_REASON_SIZE = 256
const validFrameTypes = new Set<number>([
  FrameType.DATA,
  FrameType.OPEN,
  FrameType.OPEN_ACK,
  FrameType.FIN,
  FrameType.RST,
  FrameType.WINDOW_UPDATE,
  FrameType.PING,
  FrameType.GOAWAY,
  FrameType.AUTH,
  FrameType.AUTH_ACK,
])
export const utf8Decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })

export function isOpenName(name: string): boolean {
  return name.length >= 1 && name.length <= 32 && !/[^a-z0-9-]/.test(name)
}

function protocolError(message: string): never {
  throw new MuxProtocolError(message)
}

function isIntegerInRange(value: number, min: number, max: number): boolean {
  return Number.isInteger(value) && value >= min && value <= max
}

function validateReason(bytes: Uint8Array): void {
  if (bytes.byteLength > MAX_REASON_SIZE) {
    protocolError('reason exceeds 256 bytes')
  }
  try {
    utf8Decoder.decode(bytes)
  } catch {
    protocolError('reason is not valid UTF-8')
  }
}

function validateFrame(frame: Frame): void {
  if (!frame || !validFrameTypes.has(frame.type)) {
    protocolError('unknown frame type')
  }
  if (!isIntegerInRange(frame.flags, 0, 0xff)) {
    protocolError('flags are outside the u8 range')
  }
  if (!isIntegerInRange(frame.priority, 0, 2)) {
    protocolError('priority is outside the supported range')
  }
  if (!isIntegerInRange(frame.streamId, 0, 0xffff_ffff)) {
    protocolError('streamId is outside the u32 range')
  }
  if (!(frame.payload instanceof Uint8Array)) {
    protocolError('payload must be a Uint8Array')
  }
  if (FRAME_HEADER_SIZE + frame.payload.byteLength > MAX_RECORD_BODY_SIZE) {
    protocolError('frame exceeds the maximum record body size')
  }

  const allowedFlags = frame.type === FrameType.PING ? 1 :
    frame.type === FrameType.WINDOW_UPDATE && frame.streamId === 0 ? BATCH_CREDIT_FLAG : 0
  if (frame.flags > allowedFlags) {
    protocolError('flags are not permitted for this frame')
  }
  if (frame.type !== FrameType.OPEN && frame.type !== FrameType.DATA && frame.priority !== 0) {
    protocolError('priority is not permitted for this frame')
  }

  const { payload, streamId, type } = frame
  switch (type) {
    case FrameType.DATA:
      if (streamId === 0 || payload.byteLength < 1 || payload.byteLength > MAX_DATA_PAYLOAD_SIZE) {
        protocolError('DATA requires a non-empty payload and non-zero streamId')
      }
      break
    case FrameType.OPEN: {
      if (streamId === 0 || payload.byteLength < 2) {
        protocolError('OPEN requires a non-zero streamId and a name')
      }
      const nameLength = payload[0]
      if (nameLength > 32 || nameLength > payload.byteLength - 1 ||
          !isOpenName(String.fromCharCode(...payload.subarray(1, nameLength + 1)))) {
        protocolError('Invalid OPEN name')
      }
      break
    }
    case FrameType.OPEN_ACK:
    case FrameType.FIN:
    case FrameType.RST:
      if (streamId === 0) {
        protocolError(`${FrameType[type]} requires a non-zero streamId`)
      }
      if (type === FrameType.FIN && payload.byteLength !== 0) {
        protocolError('FIN payload must be empty')
      }
      if (type === FrameType.RST) {
        if (payload.byteLength < 4) {
          protocolError('RST payload must contain a code')
        }
        validateReason(payload.subarray(4))
      }
      break
    case FrameType.WINDOW_UPDATE: {
      if (payload.byteLength !== 4) {
        protocolError('WINDOW_UPDATE payload must be four bytes')
      }
      const increment = new DataView(payload.buffer, payload.byteOffset, payload.byteLength).getUint32(0)
      if (increment === 0 || increment > 0x7fff_ffff) {
        protocolError('WINDOW_UPDATE increment is outside the supported range')
      }
      break
    }
    case FrameType.PING:
      if (streamId !== 0 || payload.byteLength !== 8) {
        protocolError('PING requires streamId 0 and an eight-byte payload')
      }
      break
    case FrameType.GOAWAY:
      if (streamId !== 0 || payload.byteLength < 8) {
        protocolError('GOAWAY requires streamId 0 and an eight-byte prefix')
      }
      validateReason(payload.subarray(8))
      break
    case FrameType.AUTH:
    case FrameType.AUTH_ACK:
      if (streamId !== 0) {
        protocolError(`${FrameType[type]} requires streamId 0`)
      }
      break
    default:
      protocolError('unknown frame type')
  }
}

export function encodeFrame(frame: Frame): Uint8Array {
  validateFrame(frame)
  const payloadLength = frame.payload.byteLength
  const bytes = new Uint8Array(FRAME_HEADER_SIZE + payloadLength)
  const view = new DataView(bytes.buffer)
  view.setUint8(0, 1)
  view.setUint8(1, frame.type)
  view.setUint8(2, frame.flags)
  view.setUint8(3, frame.priority)
  view.setUint32(4, frame.streamId)
  view.setUint32(8, payloadLength)
  bytes.set(frame.payload, FRAME_HEADER_SIZE)
  return bytes
}

export function decodeFrame(bytes: Uint8Array): Frame {
  if (!(bytes instanceof Uint8Array) || bytes.byteLength < FRAME_HEADER_SIZE) {
    protocolError('frame is shorter than its header')
  }
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  if (view.getUint8(0) !== 1) {
    protocolError('unsupported protocol version')
  }
  const type = view.getUint8(1)
  if (!validFrameTypes.has(type)) {
    protocolError('unknown frame type')
  }
  const length = view.getUint32(8)
  if (length !== bytes.byteLength - FRAME_HEADER_SIZE) {
    protocolError('frame payload length does not match its header')
  }
  const frame: Frame = {
    type: type as FrameType,
    flags: view.getUint8(2),
    priority: view.getUint8(3),
    streamId: view.getUint32(4),
    payload: bytes.slice(FRAME_HEADER_SIZE),
  }
  validateFrame(frame)
  return frame
}

export function encodeRecord(body: Uint8Array): Uint8Array {
  if (!(body instanceof Uint8Array) || body.byteLength < 1 || body.byteLength > MAX_RECORD_BODY_SIZE) {
    protocolError('record body length must be between 1 and 65535 bytes')
  }
  const record = new Uint8Array(RECORD_HEADER_SIZE + body.byteLength)
  new DataView(record.buffer).setUint16(0, body.byteLength)
  record.set(body, RECORD_HEADER_SIZE)
  return record
}

export class RecordDecoder {
  private readonly header = new Uint8Array(RECORD_HEADER_SIZE)
  private headerRead = 0
  private body?: Uint8Array
  private bodyRead = 0

  constructor(private readonly maxBodySize = MAX_RECORD_BODY_SIZE) {
    if (!isIntegerInRange(maxBodySize, 1, MAX_RECORD_BODY_SIZE)) {
      throw new RangeError('maxBodySize must be between 1 and 65535 bytes')
    }
  }

  /** Consume the iterator before feeding the next chunk. */
  *push(chunk: Uint8Array): Generator<Uint8Array> {
    if (!(chunk instanceof Uint8Array)) {
      protocolError('record chunk must be a Uint8Array')
    }
    // Retain at most one partial record and copy each received byte only once.
    let offset = 0
    while (offset < chunk.length) {
      if (!this.body) {
        const size = Math.min(RECORD_HEADER_SIZE - this.headerRead, chunk.length - offset)
        this.header.set(chunk.subarray(offset, offset + size), this.headerRead)
        this.headerRead += size
        offset += size
        if (this.headerRead < RECORD_HEADER_SIZE) return
        const length = this.header[0] * 256 + this.header[1]
        if (length === 0 || length > this.maxBodySize) {
          protocolError('record body length is outside the supported range')
        }
        this.body = new Uint8Array(length)
        this.headerRead = 0
      }
      const size = Math.min(this.body.length - this.bodyRead, chunk.length - offset)
      this.body.set(chunk.subarray(offset, offset + size), this.bodyRead)
      this.bodyRead += size
      offset += size
      if (this.bodyRead === this.body.length) {
        const body = this.body
        this.body = undefined
        this.bodyRead = 0
        yield body
      }
    }
  }
}
