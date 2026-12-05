import { sha256 } from '@noble/hashes/sha2.js'
import type { MuxSession, MuxStream } from './session'

const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true })
const digestPattern = /^[0-9a-f]{64}$/
const receiptPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const chunkSize = 16 * 1024

export class TempFileError extends Error {
  constructor(readonly status: string) {
    super(`Temp file: ${status}`)
    this.name = 'TempFileError'
  }
}

/** A ticket request binds an upload (or status query) to one placement, or a read to a receipt. */
export type TempFileIntent = { chatSpaceId: string } & (
  | { mode: 'read'; receiptId: string }
  | ({ mode: 'upload'; environmentId: string; cwd: string; operationId: string } & (
      | { sessionId: string; createRequestHash?: never }
      | { createRequestHash: string; sessionId?: never }
    ))
)

type Progress = (sent: number, total: number) => void

type Reply = { status: string; receiptId?: string; size?: number; sha256?: string }

function hex(bytes: Uint8Array): string {
  return Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')
}

function decodeReply(bytes: Uint8Array): Reply {
  try {
    const result: unknown = JSON.parse(decoder.decode(bytes))
    if (result && typeof result === 'object' && 'status' in result && typeof result.status === 'string') {
      return result as Reply
    }
  } catch {
    // The protocol never treats a missing or malformed result as completion.
  }
  throw new TempFileError('INVALID_REPLY')
}

async function readResult(stream: MuxStream): Promise<string> {
  const buffer = new Uint8Array(1024)
  let count = 0
  for await (const bytes of stream) {
    if (count + bytes.length > buffer.length) throw new TempFileError('INVALID_REPLY')
    buffer.set(bytes, count)
    count += bytes.length
  }
  const reply = decodeReply(buffer.subarray(0, count))
  if (reply.status !== 'COMPLETE') throw new TempFileError(reply.status)
  if (typeof reply.receiptId !== 'string' || !receiptPattern.test(reply.receiptId)) {
    throw new TempFileError('INVALID_REPLY')
  }
  return reply.receiptId
}

async function finishRejected(stream: MuxStream, status: string): Promise<never> {
  await stream.closeWrite()
  for await (const bytes of stream) {
    if (bytes.length !== 0) throw new TempFileError('INVALID_REPLY')
  }
  throw new TempFileError(status)
}

/** Upload over an inner session opened with a ticket scoped to this operation. */
export async function uploadTempFile(
  session: MuxSession,
  operationId: string,
  file: File,
  progress?: Progress,
): Promise<string> {
  const hash = sha256.create()
  const hashChunkSize = 1024 * 1024
  for (let offset = 0; offset < file.size; offset += hashChunkSize) {
    hash.update(new Uint8Array(await file.slice(offset, offset + hashChunkSize).arrayBuffer()))
  }
  const stream = session.openStream('file', encoder.encode(JSON.stringify({
    mode: 'upload', operationId, name: file.name, size: file.size,
    sha256: hex(hash.digest()), mediaType: file.type.split(';', 1)[0] || 'application/octet-stream',
  })), 2)
  try {
    const { status } = decodeReply(await stream.accepted)
    if (status === 'SEND') {
      progress?.(0, file.size)
      for (let offset = 0; offset < file.size; offset += chunkSize) {
        const bytes = new Uint8Array(await file.slice(offset, offset + chunkSize).arrayBuffer())
        await stream.write(bytes)
        progress?.(offset + bytes.length, file.size)
      }
    } else if (status !== 'RESULT') {
      return await finishRejected(stream, status)
    }
    await stream.closeWrite()
    return await readResult(stream)
  } catch (error) {
    stream.reset()
    throw error
  }
}

/** Reconcile a lost result; reissue a ticket for the same operation after disconnect. */
export async function queryTempUpload(session: MuxSession, operationId: string): Promise<string> {
  const stream = session.openStream('file', encoder.encode(JSON.stringify({ mode: 'status', operationId })), 2)
  try {
    const { status } = decodeReply(await stream.accepted)
    if (status !== 'RESULT') return await finishRejected(stream, status)
    await stream.closeWrite()
    return await readResult(stream)
  } catch (error) {
    stream.reset()
    throw error
  }
}

/** Stream from a read ticket scoped to the receipt. Commit the sink only after this resolves. */
export async function readTempFile(
  session: MuxSession,
  write: (bytes: Uint8Array) => void | Promise<void>,
): Promise<void> {
  const stream = session.openStream('file', encoder.encode('{"mode":"read"}'), 2)
  try {
    const { status, size, sha256: digest } = decodeReply(await stream.accepted)
    if (status !== 'READ') return await finishRejected(stream, status)
    if (typeof size !== 'number' || !Number.isSafeInteger(size) || size < 0 ||
      typeof digest !== 'string' || !digestPattern.test(digest)) {
      throw new TempFileError('INVALID_REPLY')
    }
    await stream.closeWrite()
    const hash = sha256.create()
    let count = 0
    for await (const bytes of stream) {
      count += bytes.length
      if (count > size) throw new TempFileError('SIZE_MISMATCH')
      hash.update(bytes)
      await write(bytes)
    }
    if (count !== size) throw new TempFileError('SIZE_MISMATCH')
    if (hex(hash.digest()) !== digest) throw new TempFileError('DIGEST_MISMATCH')
  } catch (error) {
    stream.reset()
    throw error
  }
}
