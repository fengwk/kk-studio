import { expect, it, vi } from 'vitest'
import { encodeMuxMessage, MuxMessageDecoder } from './codec'

it('encodes a u32 big-endian length and decodes split and coalesced bodies', () => {
  const first = new Uint8Array(258).fill(5)
  const second = Uint8Array.of(7)
  const encoded = encodeMuxMessage(first, 258)
  const next = encodeMuxMessage(second, 258)
  expect(encoded.slice(0, 4)).toEqual(Uint8Array.of(0, 0, 1, 2))
  const decoder = new MuxMessageDecoder(258)
  expect([...decoder.push(encoded.subarray(0, 3))]).toEqual([])
  expect([...decoder.push(encoded.subarray(3, 6))]).toEqual([])
  const tail = new Uint8Array(encoded.length - 6 + next.length)
  tail.set(encoded.subarray(6))
  tail.set(next, encoded.length - 6)
  expect([...decoder.push(tail)]).toEqual([first, second])
  expect(() => decoder.finish()).not.toThrow()
})

it('bounds allocations for a maximum u32 declaration and tiny fragments', () => {
  const decoder = new MuxMessageDecoder(0xffff_ffff)
  const header = new Uint8Array(4).fill(255)
  const byte = Uint8Array.of(1)
  const sizes: number[] = []
  vi.stubGlobal('Uint8Array', new Proxy(Uint8Array, {
    construct(target, args) {
      if (args[0] > 16_384) throw new Error('oversized allocation')
      sizes.push(args[0])
      return Reflect.construct(target, args)
    },
  }))
  try {
    decoder.push(header).next()
    for (let i = 0; i < 16_385; i++) decoder.push(byte).next()
  } finally {
    vi.unstubAllGlobals()
  }
  expect(sizes).toEqual([16_384, 16_384])
  expect(() => decoder.finish()).toThrow('Truncated Mux message')
})

it.each([0, 3, 0x8000_0000])('rejects length %i against a maximum of 2', length => {
  if (length <= 3) expect(() => encodeMuxMessage(new Uint8Array(length), 2)).toThrow('Invalid Mux message length')
  const header = new Uint8Array(4)
  new DataView(header.buffer).setUint32(0, length)
  expect(() => [...new MuxMessageDecoder(2).push(header)]).toThrow('Invalid Mux message length')
})

it.each([1, 4, 5])('reports truncation at byte %i rather than clean EOF', size => {
  const decoder = new MuxMessageDecoder(2)
  const encoded = encodeMuxMessage(Uint8Array.of(1, 2), 2)
  expect([...decoder.push(encoded.slice(0, size))]).toEqual([])
  expect(() => decoder.finish()).toThrow('Truncated Mux message')
})
