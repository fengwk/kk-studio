import { MuxProtocolError } from './frame'

const HEADER_SIZE = 4

function validateMaximum(max: number): void {
  if (!Number.isInteger(max) || max < 1 || max > 0xffff_ffff) {
    throw new RangeError('Message maximum must be between 1 and 4294967295 bytes')
  }
}

function validateLength(length: number, max: number): void {
  if (length < 1 || length > max) throw new MuxProtocolError('Invalid Mux message length')
}

export function encodeMuxMessage(bytes: Uint8Array, max: number): Uint8Array {
  validateMaximum(max)
  validateLength(bytes.length, max)
  const message = new Uint8Array(HEADER_SIZE + bytes.length)
  new DataView(message.buffer).setUint32(0, bytes.length)
  message.set(bytes, HEADER_SIZE)
  return message
}

export class MuxMessageDecoder {
  private readonly header = new Uint8Array(HEADER_SIZE)
  private headerRead = 0
  private body?: Uint8Array
  private bodyRead = 0

  constructor(private readonly max: number) {
    validateMaximum(max)
  }

  /** Consume the iterator before feeding the next chunk or calling finish. */
  *push(chunk: Uint8Array): Generator<Uint8Array> {
    let offset = 0
    while (offset < chunk.length) {
      if (!this.body) {
        const size = Math.min(HEADER_SIZE - this.headerRead, chunk.length - offset)
        this.header.set(chunk.subarray(offset, offset + size), this.headerRead)
        offset += size
        this.headerRead += size
        if (this.headerRead < HEADER_SIZE) return
        const length = new DataView(this.header.buffer).getUint32(0)
        validateLength(length, this.max)
        this.body = new Uint8Array(length)
        this.headerRead = 0
      }
      const size = Math.min(this.body.length - this.bodyRead, chunk.length - offset)
      this.body.set(chunk.subarray(offset, offset + size), this.bodyRead)
      offset += size
      this.bodyRead += size
      if (this.bodyRead === this.body.length) {
        const body = this.body
        this.body = undefined
        this.bodyRead = 0
        yield body
      }
    }
  }

  /** Clean EOF is valid only between messages. */
  finish(): void {
    if (this.headerRead || this.body) throw new MuxProtocolError('Truncated Mux message')
  }
}
