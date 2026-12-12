import { MuxProtocolError } from './frame'

const HEADER_SIZE = 4
const PART_SIZE = 16_384

/** Distinguish message framing failures from stream and transport errors. */
export class MuxMessageError extends MuxProtocolError {}

function validateMaximum(max: number): void {
  if (!Number.isInteger(max) || max < 1 || max > 0xffff_ffff) {
    throw new RangeError('Message maximum must be between 1 and 4294967295 bytes')
  }
}

function validateLength(length: number, max: number): void {
  if (length < 1 || length > max) throw new MuxMessageError('Invalid Mux message length')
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
  private bodyLength = 0
  private readonly parts: Uint8Array[] = []
  private bodyRead = 0

  constructor(private readonly max: number) {
    validateMaximum(max)
  }

  /** Consume the iterator before feeding the next chunk or calling finish. */
  *push(chunk: Uint8Array): Generator<Uint8Array> {
    let offset = 0
    while (offset < chunk.length) {
      if (!this.bodyLength) {
        const size = Math.min(HEADER_SIZE - this.headerRead, chunk.length - offset)
        this.header.set(chunk.subarray(offset, offset + size), this.headerRead)
        offset += size
        this.headerRead += size
        if (this.headerRead < HEADER_SIZE) return
        const length = new DataView(this.header.buffer).getUint32(0)
        validateLength(length, this.max)
        this.bodyLength = length
        this.headerRead = 0
        if (offset === chunk.length) return
      }
      // Allocate by bytes received, not by declared length or number of fragments.
      const partOffset = this.bodyRead % PART_SIZE
      if (partOffset === 0) {
        this.parts.push(new Uint8Array(Math.min(PART_SIZE, this.bodyLength - this.bodyRead)))
      }
      const part = this.parts[this.parts.length - 1]
      const size = Math.min(part.length - partOffset, chunk.length - offset)
      part.set(chunk.subarray(offset, offset + size), partOffset)
      offset += size
      this.bodyRead += size
      if (this.bodyRead === this.bodyLength) {
        const body = this.parts.length === 1 ? part : new Uint8Array(this.bodyLength)
        if (this.parts.length > 1) {
          this.parts.forEach((bytes, index) => body.set(bytes, index * PART_SIZE))
        }
        this.parts.length = 0
        this.bodyLength = 0
        this.bodyRead = 0
        yield body
      }
    }
  }

  /** Clean EOF is valid only between messages. */
  finish(): void {
    if (this.headerRead || this.bodyLength) throw new MuxMessageError('Truncated Mux message')
  }
}
