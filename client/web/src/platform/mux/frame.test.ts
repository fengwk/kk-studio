import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
  decodeFrame,
  encodeFrame,
  encodeRecord,
  ErrorCode,
  FrameType,
  MuxProtocolError,
  RecordDecoder,
  type Frame,
} from './frame'

interface GoldenFrame {
  name: string
  type: keyof typeof FrameType
  flags: number
  priority: number
  streamId: number
  payloadHex: string
  recordHex: string
}

interface RepeatedPayload {
  byteHex: string
  count: number
}

interface GoldenFixtures {
  frames: GoldenFrame[]
  largeFrames: Array<{
    name: string
    type: keyof typeof FrameType
    flags: number
    priority: number
    streamId: number
    payloadRepeat: RepeatedPayload
    recordPrefixHex: string
  }>
  invalid: Array<{ name: string; recordHex: string; error: keyof typeof ErrorCode }>
  largeInvalid: Array<{
    name: string
    recordPrefixHex: string
    payloadRepeat: RepeatedPayload
    error: keyof typeof ErrorCode
  }>
}

const fixtures = JSON.parse(
  readFileSync(
    resolve(process.cwd(), '../../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/frames.json'),
    'utf8',
  ),
) as GoldenFixtures

function fromHex(hex: string): Uint8Array {
  return Uint8Array.from(Buffer.from(hex, 'hex'))
}

function toHex(bytes: Uint8Array): string {
  return Buffer.from(bytes).toString('hex')
}

function repeatHex(payload: RepeatedPayload): Uint8Array {
  const byte = fromHex(payload.byteHex)
  return Uint8Array.from({ length: payload.count }, () => byte[0] ?? 0)
}

function frameFromGolden(golden: GoldenFrame): Frame {
  return {
    type: FrameType[golden.type],
    flags: golden.flags,
    priority: golden.priority,
    streamId: golden.streamId,
    payload: fromHex(golden.payloadHex),
  }
}

function expectProtocolError(action: () => unknown): void {
  expect(action).toThrowError(MuxProtocolError)
}

describe('mux wire frame codec', () => {
  it('assigns UNAVAILABLE the interoperable wire code 11', () => {
    expect(ErrorCode.UNAVAILABLE).toBe(11)
  })

  it('matches every valid golden record byte-for-byte and decodes its frame', () => {
    for (const golden of fixtures.frames) {
      const frame = frameFromGolden(golden)
      const encoded = encodeRecord(encodeFrame(frame))
      expect(toHex(encoded), golden.name).toBe(golden.recordHex)
      const decoded = decodeFrame(encoded.subarray(2))
      expect(decoded).toEqual(frame)
    }
  })

  it('encodes and decodes the maximum DATA payload golden frame', () => {
    for (const golden of fixtures.largeFrames) {
      const frame: Frame = {
        type: FrameType[golden.type],
        flags: golden.flags,
        priority: golden.priority,
        streamId: golden.streamId,
        payload: repeatHex(golden.payloadRepeat),
      }
      const record = encodeRecord(encodeFrame(frame))
      expect(toHex(record.subarray(0, 14)), golden.name).toBe(golden.recordPrefixHex)
      expect(decodeFrame(record.subarray(2))).toEqual(frame)
    }
  })

  it('rejects all invalid golden frame records as protocol errors', () => {
    for (const golden of fixtures.invalid) {
      expectProtocolError(() => decodeFrame(fromHex(golden.recordHex).subarray(2)))
      expect(golden.error).toBe('PROTOCOL_ERROR')
    }
    for (const golden of fixtures.largeInvalid) {
      const body = new Uint8Array(12 + golden.payloadRepeat.count)
      body.set(fromHex(golden.recordPrefixHex), 0)
      body.set(repeatHex(golden.payloadRepeat), 12)
      expectProtocolError(() => decodeFrame(body))
      expect(golden.error).toBe('PROTOCOL_ERROR')
    }
  })

  it('allows the batch flag only on connection WINDOW_UPDATE', () => {
    const update: Frame = {
      type: FrameType.WINDOW_UPDATE, streamId: 0, flags: 1, priority: 0, payload: Uint8Array.of(0, 0, 0, 1),
    }
    const encoded = encodeFrame(update)
    expect(decodeFrame(encoded)).toEqual(update)
    expectProtocolError(() => encodeFrame({ ...update, streamId: 1 }))
    const streamUpdate = encoded.slice()
    streamUpdate[7] = 1
    expectProtocolError(() => decodeFrame(streamUpdate))
    encoded[2] = 2
    expectProtocolError(() => decodeFrame(encoded))
  })

  it('frames records across fragmented and coalesced byte chunks', () => {
    const recordA = encodeRecord(encodeFrame(frameFromGolden(fixtures.frames[0]!)))
    const recordB = encodeRecord(encodeFrame(frameFromGolden(fixtures.frames[1]!)))
    const decoder = new RecordDecoder()
    expect([...decoder.push(recordA.subarray(0, 1))]).toEqual([])
    expect([...decoder.push(recordA.subarray(1, 7))]).toEqual([])
    const complete = Uint8Array.from([...recordA.subarray(7), ...recordB])
    const bodies = [...decoder.push(complete)]
    expect(bodies.map((body) => toHex(encodeRecord(body)))).toEqual([
      toHex(recordA),
      toHex(recordB),
    ])
    expect(bodies.map(decodeFrame)).toEqual([
      frameFromGolden(fixtures.frames[0]!),
      frameFromGolden(fixtures.frames[1]!),
    ])
  })

  it('rejects empty, oversized, and truncated record framing correctly', () => {
    expectProtocolError(() => encodeRecord(new Uint8Array(0)))
    expectProtocolError(() => encodeRecord(new Uint8Array(65_536)))
    expectProtocolError(() => encodeFrame({
      type: FrameType.AUTH,
      flags: 0,
      priority: 0,
      streamId: 0,
      payload: new Uint8Array(65_524),
    }))
    expectProtocolError(() => [...new RecordDecoder().push(Uint8Array.of(0, 0))])
    expectProtocolError(() => [...new RecordDecoder(1).push(Uint8Array.of(0, 2))])
    const decoder = new RecordDecoder()
    expect([...decoder.push(Uint8Array.of(0, 2, 0xaa))]).toEqual([])
    expect([...decoder.push(Uint8Array.of(0xbb))]).toEqual([Uint8Array.of(0xaa, 0xbb)])
  })

  it('resumes at the next record when parsing a coalesced chunk', () => {
    const recordA = encodeRecord(Uint8Array.of(0xaa))
    const recordB = encodeRecord(Uint8Array.of(0xbb))
    const decoder = new RecordDecoder()
    const first = decoder.push(Uint8Array.from([...recordA, ...recordB]))
    expect(first.next().value).toEqual(Uint8Array.of(0xaa))
    expect([...first]).toEqual([Uint8Array.of(0xbb)])
    expect([...decoder.push(new Uint8Array(0))]).toEqual([])
  })
})
