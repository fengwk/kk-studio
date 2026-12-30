import assert from 'node:assert/strict'
import test from 'node:test'

import { TINY_PNG } from '../lib/fixtures.mjs'
import { requireReadImageResource } from '../lib/harness.mjs'
import { uploadPng } from '../lib/image-attachment.mjs'

const uploadId = '9007199254740993'
const blobId = '9223372036854775807'
const fileToken = '00000000-0000-4000-8000-000000000001'

test('PNG reservation and completion preserve decimal upload and blob IDs', async (t) => {
  const url = 'http://fixture.invalid/put'
  const headers = { 'content-type': 'image/png' }
  const ready = { type: 'READY', id: uploadId, blobId }
  const calls = []
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    calls.push([options.method, path])
    assert.deepEqual(options.headers, headers)
    assert.deepEqual(options.body, TINY_PNG)
    return new Response(null, { status: 204 })
  })
  const ctx = {
    async call(method, path) {
      calls.push([method, path])
      return { json: path.endsWith('/complete') ? ready : {
        type: 'PENDING', id: uploadId, presignedPut: { method: 'PUT', url, headers },
      } }
    },
  }
  assert.deepEqual(await uploadPng(ctx), ready)
  assert.deepEqual(calls, [
    ['POST', '/api/platform/storage/uploads'],
    ['PUT', url],
    ['POST', `/api/platform/storage/uploads/${uploadId}/complete`],
  ])
  await assert.rejects(uploadPng({ call: async () => ({ json: { ...ready, blobId: fileToken } }) }), /PNG blob id/)
  assert.equal(calls.length, 3, 'a READY response must not issue a PUT')
})

test('durable read image reference carries a file token, not a blob ID', () => {
  const entries = (resource) => [{ entryType: 'MESSAGE', payload: { message: { role: 'TOOL', contents: [
    { type: 'tool_result', toolName: 'read', error: false, contents: [resource] },
  ] } } }]
  const base = { type: 'resource', imageTier: '720P' }
  const image = { ...base, fileToken }
  assert.equal(requireReadImageResource(entries(image)), image)
  assert.throws(() => requireReadImageResource(entries({ ...base, blobId })), /canonical UUID read image fileToken/)
})
