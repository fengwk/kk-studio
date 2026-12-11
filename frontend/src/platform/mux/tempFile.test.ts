import { create, fromBinary, toBinary } from '@bufbuild/protobuf'
import { sha256 } from '@noble/hashes/sha2.js'
import { describe, expect, it, vi } from 'vitest'
import { EndToEndOpenSchema } from '@/shared/api/generated/control_pb'
import { FileOpenSchema, FileReplySchema } from '@/shared/api/generated/file_pb'
import type { MuxStream } from './session'
import { queryTempUpload, readTempFile, uploadTempFile, type TempFileConnection } from './tempFile'

const RECEIPT = '11111111-2222-4333-8444-555555555555'
const OPERATION = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee'
const encoder = new TextEncoder()

function reply(status: string, values: { receiptId?: string; size?: bigint; sha256?: string } = {}) {
  return toBinary(FileReplySchema, create(FileReplySchema, { status, ...values }))
}

function delimited(bytes: Uint8Array): Uint8Array {
  const result = new Uint8Array(bytes.length + 4)
  new DataView(result.buffer).setUint32(0, bytes.length)
  result.set(bytes, 4)
  return result
}

function stream(accepted: Uint8Array, chunks: Uint8Array[] = []): MuxStream {
  return {
    id: 1,
    type: 'file',
    priority: 2,
    accepted: Promise.resolve(accepted),
    write: vi.fn(async () => {}),
    closeWrite: vi.fn(async () => {}),
    reset: vi.fn(),
    async *[Symbol.asyncIterator]() {
      yield* chunks
    },
  }
}

function inspectOpen(params: Uint8Array) {
  const endToEnd = fromBinary(EndToEndOpenSchema, params)
  return { reference: endToEnd.reference, file: fromBinary(FileOpenSchema, endToEnd.params) }
}

function connectionWith(fileStream: MuxStream, route: 'Relay' | 'P2P' = 'P2P') {
  const openStream = vi.fn(async (_type: 'file', _params: Uint8Array, _priority: number) => ({ stream: fileStream, route }))
  const connection = { openStream } as unknown as TempFileConnection
  return { connection, openStream }
}

describe('temp file protobuf streams', () => {
  it('uploads FileOpen metadata with EndToEndOpen reference and returns the stream route', async () => {
    const payload = 'protobuf upload'
    const streamValue = stream(reply('SEND'), [delimited(reply('COMPLETE', { receiptId: RECEIPT }))])
    const { connection, openStream } = connectionWith(streamValue, 'Relay')
    const file = new File([payload], 'notes.txt', { type: 'text/plain; charset=utf-8' })
    const progress: number[] = []

    const result = await uploadTempFile(connection, OPERATION, file, sent => progress.push(sent))

    const opened = inspectOpen(openStream.mock.calls[0]![1])
    expect(opened.reference).toBe(OPERATION)
    expect(opened.file).toMatchObject({ mode: 'upload', name: 'notes.txt', mediaType: 'text/plain', size: BigInt(payload.length) })
    expect(opened.file.sha256).toBe(Array.from(sha256(new TextEncoder().encode(payload)), byte => byte.toString(16).padStart(2, '0')).join(''))
    expect(Array.from(vi.mocked(streamValue.write).mock.calls[0]?.[0] ?? [])).toEqual(Array.from(new TextEncoder().encode(payload)))
    expect(progress).toEqual([0, payload.length])
    expect(result).toEqual({ receiptId: RECEIPT, route: 'Relay' })
  })

  it('queries an upload by operation reference and decodes a length-delimited FileReply', async () => {
    const value = stream(reply('RESULT'), [delimited(reply('COMPLETE', { receiptId: RECEIPT }))])
    const { connection, openStream } = connectionWith(value)

    await expect(queryTempUpload(connection, OPERATION)).resolves.toEqual({ receiptId: RECEIPT, route: 'P2P' })
    expect(inspectOpen(openStream.mock.calls[0]![1])).toMatchObject({
      reference: OPERATION, file: { mode: 'status' },
    })
  })

  it('reads bytes from a protobuf FileOpen stream and verifies the declared size and digest', async () => {
    const data = encoder.encode('read payload')
    const digest = Array.from(sha256(data), byte => byte.toString(16).padStart(2, '0')).join('')
    const value = stream(reply('READ', { size: BigInt(data.length), sha256: digest }), [data])
    const { connection, openStream } = connectionWith(value)
    const received: Uint8Array[] = []

    await expect(readTempFile(connection, OPERATION, bytes => { received.push(bytes) })).resolves.toBe('P2P')
    expect(inspectOpen(openStream.mock.calls[0]![1])).toMatchObject({
      reference: OPERATION, file: { mode: 'read' },
    })
    expect(Buffer.concat(received.map(bytes => Buffer.from(bytes)))).toEqual(Buffer.from(data))
  })

  it('rejects a read whose bytes do not match the FileReply digest', async () => {
    const data = encoder.encode('incorrect bytes')
    const value = stream(reply('READ', { size: BigInt(data.length), sha256: '00'.repeat(32) }), [data])
    const { connection } = connectionWith(value)

    await expect(readTempFile(connection, OPERATION, () => {})).rejects.toMatchObject({ status: 'DIGEST_MISMATCH' })
    expect(value.reset).toHaveBeenCalledOnce()
  })
})
