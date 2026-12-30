import { createHash } from 'node:crypto'
import { TINY_PNG } from './fixtures.mjs'
import { assert, canonicalId } from './http.mjs'

export async function uploadPng(ctx, content = TINY_PNG, filename = 'tiny.png') {
  // PNG IHDR dimensions; these fixtures are uploaded without resizing.
  const width = content.readUInt32BE(16)
  const height = content.readUInt32BE(20)
  const sha256 = createHash('sha256').update(content).digest('hex')
  const { json: pending } = await ctx.call('POST', '/api/platform/storage/uploads', {
    filename,
    mediaType: 'image/png',
    originalWidth: width,
    originalHeight: height,
    storedWidth: width,
    storedHeight: height,
    sizeBytes: String(content.length),
    sha256,
  })
  const uploadId = canonicalId(pending?.id, 'PNG upload id')
  assert(!('bucket' in pending) && !('key' in pending), 'invalid PNG upload reservation')
  if (pending.type === 'READY') {
    return assertReady(pending, uploadId)
  }
  assert(pending.type === 'PENDING' && pending.presignedPut?.method === 'PUT' && !('blobId' in pending), 'expected a pending PNG PUT upload')
  const put = await fetch(pending.presignedPut.url, {
    method: 'PUT',
    headers: pending.presignedPut.headers || {},
    body: content,
    signal: AbortSignal.timeout(15_000),
  }).catch((error) => {
    const { origin } = new URL(pending.presignedPut.url)
    throw new Error(`presigned PNG PUT could not reach ${origin}: ${error.cause?.code ?? error.name}`, { cause: error })
  })
  assert(put.ok, `presigned PNG PUT failed: ${put.status}`)
  const { json: ready } = await ctx.call(
    'POST',
    `/api/platform/storage/uploads/${uploadId}/complete`,
  )
  return assertReady(ready, uploadId)
}

function assertReady(upload, uploadId) {
  assert(upload?.type === 'READY' && upload.id === uploadId && !('presignedPut' in upload), 'expected the reserved READY PNG upload')
  canonicalId(upload.blobId, 'PNG blob id')
  return upload
}
