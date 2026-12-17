import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import test from 'node:test'
import { REPO_ROOT } from '../../../lib/repo-root.mjs'
import { openStudioWebSocket } from '../lib/http.mjs'

class FakeWebSocket extends EventTarget {
  constructor(url, options) {
    super()
    this.url = String(url)
    this.options = options
  }
}

test('Studio event sockets carry the authoritative frontend manifest build version', (t) => {
  const originalWebSocket = globalThis.WebSocket
  const sockets = []
  globalThis.WebSocket = class extends FakeWebSocket {
    constructor(url, options) {
      super(url, options)
      sockets.push(this)
    }
  }
  t.after(() => { globalThis.WebSocket = originalWebSocket })

  const baseUrl = 'http://127.0.0.1:5181'
  openStudioWebSocket(baseUrl, '/ws/client?keep=this&build=stale', { Cookie: 'session', Origin: baseUrl })

  assert.equal(sockets.length, 1)
  const url = new URL(sockets[0].url)
  const frontendVersion = JSON.parse(readFileSync(path.join(REPO_ROOT, 'client/web/package.json'), 'utf8')).version
  assert.equal(url.pathname, '/ws/client')
  assert.equal(url.searchParams.get('build'), frontendVersion)
  assert.equal(url.searchParams.get('keep'), 'this')
  assert.deepEqual(sockets[0].options, { headers: { Cookie: 'session', Origin: baseUrl } })
})
