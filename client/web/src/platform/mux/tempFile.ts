import { fromBinary, toBinary, create } from '@bufbuild/protobuf'
import { sha256 } from '@noble/hashes/sha2.js'
import { MuxMessageDecoder, MuxMessageError } from './codec'
import type { MuxStream } from './session'
import { EndToEndOpenSchema } from '@/shared/api/generated/control_pb'
import { FileOpenSchema, FileReplySchema } from '@/shared/api/generated/file_pb'

const digestPattern = /^[0-9a-f]{64}$/
const chunkSize = 16 * 1024

export class TempFileError extends Error {
  constructor(readonly status: string) {
    super(`Temp file: ${status}`)
    this.name = 'TempFileError'
  }
}

export type TempFileRoute = 'Relay' | 'P2P'
export type TempFileConnection = {
  openStream(
    type: 'file', params: Uint8Array, priority: number, signal?: AbortSignal,
  ): Promise<{ stream: MuxStream; route: TempFileRoute }>
}
export type TempFileResult = { receiptId: string; route: TempFileRoute }
type Progress = (sent: number, total: number) => void

type Reply = { status: string; receiptId?: bigint; size?: bigint; sha256: string }

function hex(bytes: Uint8Array): string {
  return Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')
}

function encodeForOperation(operationId: string, mode: string, values: {
  name?: string; mediaType?: string; size?: number; sha256?: string
} = {}): Uint8Array {
  const endToEndOpen = create(EndToEndOpenSchema, {
    reference: operationId, bindingEpoch: 0n, params: toBinary(FileOpenSchema, create(FileOpenSchema, {
      mode,
      name: values.name ?? '',
      mediaType: values.mediaType ?? '',
      ...(values.size === undefined ? {} : { size: BigInt(values.size) }),
      sha256: values.sha256 ?? '',
    })),
  })
  return toBinary(EndToEndOpenSchema, endToEndOpen)
}

function decodeReply(bytes: Uint8Array): Reply {
  try {
    const result = fromBinary(FileReplySchema, bytes)
    if (!result.status) throw new Error('missing status')
    return result
  } catch {
    throw new TempFileError('INVALID_REPLY')
  }
}

async function readOneReply(stream: MuxStream): Promise<Reply> {
  const decoder = new MuxMessageDecoder(1024)
  let body: Uint8Array | undefined
  try {
    for await (const chunk of stream) {
      for (const message of decoder.push(chunk)) {
        if (body) throw new TempFileError('INVALID_REPLY')
        body = message
      }
    }
    decoder.finish()
  } catch (error) {
    if (error instanceof MuxMessageError) throw new TempFileError('INVALID_REPLY')
    throw error
  }
  if (!body) throw new TempFileError('INVALID_REPLY')
  return decodeReply(body)
}

async function readResult(stream: MuxStream): Promise<string> {
  const reply = await readOneReply(stream)
  if (reply.status !== 'COMPLETE') throw new TempFileError(reply.status)
  if (reply.receiptId === undefined || reply.receiptId <= 0n) throw new TempFileError('INVALID_REPLY')
  return reply.receiptId.toString()
}

async function finishRejected(stream: MuxStream, status: string): Promise<never> {
  await stream.closeWrite()
  for await (const bytes of stream) {
    if (bytes.length !== 0) throw new TempFileError('INVALID_REPLY')
  }
  throw new TempFileError(status)
}

/** Upload on a granted end-to-end file stream. */
export async function uploadTempFile(
  connection: TempFileConnection,
  operationId: string,
  file: File,
  progress?: Progress,
  signal?: AbortSignal,
  onRoute?: (route: TempFileRoute) => void,
): Promise<TempFileResult> {
  signal?.throwIfAborted()
  const hash = sha256.create()
  const hashChunkSize = 1024 * 1024
  for (let offset = 0; offset < file.size; offset += hashChunkSize) {
    const chunk = await file.slice(offset, offset + hashChunkSize).arrayBuffer()
    signal?.throwIfAborted()
    hash.update(new Uint8Array(chunk))
  }
  const params = encodeForOperation(operationId, 'upload', {
    name: file.name, size: file.size,
    sha256: hex(hash.digest()), mediaType: file.type.split(';', 1)[0] || 'application/octet-stream',
  })
  const { stream, route } = await connection.openStream('file', params, 2, signal)
  try {
    onRoute?.(route)
    const { status } = decodeReply(await stream.accepted)
    if (status === 'SEND') {
      progress?.(0, file.size)
      for (let offset = 0; offset < file.size; offset += chunkSize) {
        signal?.throwIfAborted()
        const bytes = new Uint8Array(await file.slice(offset, offset + chunkSize).arrayBuffer())
        await stream.write(bytes)
        progress?.(offset + bytes.length, file.size)
      }
    } else if (status !== 'RESULT') {
      return await finishRejected(stream, status)
    }
    await stream.closeWrite()
    return { receiptId: await readResult(stream), route }
  } catch (error) {
    stream.reset()
    throw error
  }
}

/** Reconcile a lost result without blindly re-uploading bytes. */
export async function queryTempUpload(
  connection: TempFileConnection, operationId: string, signal?: AbortSignal,
  onRoute?: (route: TempFileRoute) => void,
): Promise<TempFileResult> {
  const { stream, route } = await connection.openStream('file', encodeForOperation(operationId, 'status'), 2, signal)
  try {
    onRoute?.(route)
    const { status } = decodeReply(await stream.accepted)
    if (status !== 'RESULT') return await finishRejected(stream, status)
    await stream.closeWrite()
    return { receiptId: await readResult(stream), route }
  } catch (error) {
    stream.reset()
    throw error
  }
}

/** Stream a granted receipt, validating the declared size and SHA-256 before success. */
export async function readTempFile(
  connection: TempFileConnection,
  operationId: string,
  write: (bytes: Uint8Array) => void | Promise<void>,
  signal?: AbortSignal,
  onRoute?: (route: TempFileRoute) => void,
): Promise<TempFileRoute> {
  const params = encodeForOperation(operationId, 'read')
  const { stream, route } = await connection.openStream('file', params, 2, signal)
  try {
    onRoute?.(route)
    const { status, size, sha256: digest } = decodeReply(await stream.accepted)
    if (status !== 'READ') return await finishRejected(stream, status)
    if (size === undefined || size < 0n || size > BigInt(Number.MAX_SAFE_INTEGER) || !digestPattern.test(digest)) {
      throw new TempFileError('INVALID_REPLY')
    }
    await stream.closeWrite()
    const hash = sha256.create()
    let count = 0
    for await (const bytes of stream) {
      signal?.throwIfAborted()
      count += bytes.length
      if (count > Number(size)) throw new TempFileError('SIZE_MISMATCH')
      hash.update(bytes)
      await write(bytes)
    }
    if (count !== Number(size)) throw new TempFileError('SIZE_MISMATCH')
    if (hex(hash.digest()) !== digest) throw new TempFileError('DIGEST_MISMATCH')
    return route
  } catch (error) {
    stream.reset()
    throw error
  }
}
