import { create, fromBinary, toBinary } from '@bufbuild/protobuf'
import { sha256 } from '@noble/hashes/sha2.js'
import { describe, expect, it, vi } from 'vitest'
import { EndToEndOpenSchema } from '@/shared/api/generated/control_pb'
import { FileOpenSchema, FileReplySchema } from '@/shared/api/generated/file_pb'
import { MuxError, type MuxStream } from './session'
import { queryTempUpload, readTempFile, uploadTempFile, type TempFileConnection } from './tempFile'

const RECEIPT = '9223372036854775807'
const OPERATION = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee'
const encoder = new TextEncoder()

function reply(status: string, values: { receiptId?: bigint; size?: bigint; sha256?: string } = {}) {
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
  it('does not read or open an already cancelled upload', async () => {
    const file = new File(['payload'], 'upload.bin')
    const slice = vi.spyOn(file, 'slice')
    const { connection, openStream } = connectionWith(stream(reply('SEND')))
    const signal = AbortSignal.abort(new Error('cancel upload'))
    await expect(uploadTempFile(connection, OPERATION, file, undefined, signal)).rejects.toBe(signal.reason)
    expect(slice).not.toHaveBeenCalled()
    expect(openStream).not.toHaveBeenCalled()
  })

  it.each([1, 1024 * 1024 + 1])('stops hashing a %i-byte file when cancelled during the first read', async size => {
    const controller = new AbortController()
    const file = new File([new Uint8Array(size)], 'upload.bin')
    const first = file.slice(0, 1024 * 1024)
    let release!: (bytes: ArrayBuffer) => void
    const pending = new Promise<ArrayBuffer>(resolve => { release = resolve })
    const read = vi.spyOn(first, 'arrayBuffer').mockReturnValue(pending)
    const slice = vi.spyOn(file, 'slice').mockReturnValueOnce(first)
    const { connection, openStream } = connectionWith(stream(reply('SEND')))
    const upload = uploadTempFile(connection, OPERATION, file, undefined, controller.signal)
    controller.abort(new Error('cancel upload'))
    release(new ArrayBuffer(first.size))
    await expect(upload).rejects.toBe(controller.signal.reason)
    expect(read).toHaveBeenCalledTimes(1)
    expect(slice).toHaveBeenCalledTimes(1)
    expect(openStream).not.toHaveBeenCalled()
  })

  it('uploads FileOpen metadata with EndToEndOpen reference and returns the stream route', async () => {
    const payload = 'protobuf upload'
    const streamValue = stream(reply('SEND'), [delimited(reply('COMPLETE', { receiptId: BigInt(RECEIPT) }))])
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
    const value = stream(reply('RESULT'), [delimited(reply('COMPLETE', { receiptId: BigInt(RECEIPT) }))])
    const { connection, openStream } = connectionWith(value)

    await expect(queryTempUpload(connection, OPERATION)).resolves.toEqual({ receiptId: RECEIPT, route: 'P2P' })
    expect(inspectOpen(openStream.mock.calls[0]![1])).toMatchObject({
      reference: OPERATION, file: { mode: 'status' },
    })
  })

  const complete = delimited(reply('COMPLETE', { receiptId: BigInt(RECEIPT) }))

  it('accepts a fragmented final reply at the 1024-byte body limit', async () => {
    const body = reply('COMPLETE', { receiptId: BigInt(RECEIPT), sha256: 'a'.repeat(1024 - complete.length + 1) })
    expect(body).toHaveLength(1024)
    const chunks = Array.from(delimited(body), byte => Uint8Array.of(byte))
    const { connection } = connectionWith(stream(reply('RESULT'), chunks))
    await expect(queryTempUpload(connection, OPERATION)).resolves.toMatchObject({ receiptId: RECEIPT })
  })

  it.each([
    ['missing', []],
    ['empty', [new Uint8Array(4)]],
    ['absent receipt ID', [delimited(reply('COMPLETE'))]],
    ['zero receipt ID', [delimited(reply('COMPLETE', { receiptId: 0n }))]],
    ['negative receipt ID', [delimited(reply('COMPLETE', { receiptId: -1n }))]],
    ['oversized', [delimited(reply('COMPLETE', { receiptId: BigInt(RECEIPT), sha256: 'a'.repeat(1024) }))]],
    ['truncated', [complete.slice(0, -1)]],
    ['coalesced duplicate', [Uint8Array.of(...complete, ...complete)]],
    ['separate duplicate', [complete, complete]],
    ['trailing byte', [complete, Uint8Array.of(0)]],
  ] as const)('rejects a %s final reply', async (_, chunks) => {
    const value = stream(reply('RESULT'), [...chunks])
    const { connection } = connectionWith(value)
    await expect(queryTempUpload(connection, OPERATION)).rejects.toMatchObject({ name: 'TempFileError', status: 'INVALID_REPLY' })
    expect(value.reset).toHaveBeenCalledOnce()
  })

  it.each([new MuxError(1, 'reset'), new Error('IO')])('requires FIN and preserves %s', async error => {
    const value = stream(reply('RESULT'))
    value[Symbol.asyncIterator] = async function* () {
      yield complete
      throw error
    }
    const { connection } = connectionWith(value)
    await expect(queryTempUpload(connection, OPERATION)).rejects.toBe(error)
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
