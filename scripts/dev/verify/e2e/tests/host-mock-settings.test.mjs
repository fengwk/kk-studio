import assert from 'node:assert/strict'
import test from 'node:test'

import { allowHostMockLoopback } from '../lib/host-mock-settings.mjs'
import { runComposerMatrix } from '../ui/composer-matrix.mjs'

test('only matrix cases creating a local provider request the host mock allowlist', async () => {
  const localCases = []
  await runComposerMatrix({
    run: async (id, _title, _execute, options) => {
      if (options?.hostMock) localCases.push(id)
    },
  })
  assert.deepEqual(localCases, [
    'ui.chat-space.composer.history_order_boundaries',
    'ui.chat-space.composer.duplicate_entries',
    'ui.chat-space.thread.snapshot_reload',
    'ui.chat-space.composer.settings_controls_batch',
    'ui.chat-space.composer.active_append_yolo',
    'ui.chat-space.composer.multi_pane_settings_isolation',
    'ui.chat-space.footer.readonly_facts',
    'ui.chat-space.tool_card.streaming_layout_scroll',
    'ui.chat-space.task_status.async_thread_approval',
  ])
})

function settings(version = '7') {
  return {
    tool: {},
    aiRuntime: {},
    environment: {},
    backendNetwork: {
      proxyUrl: null,
      noProxyHosts: '',
      allowedPrivateDestinations: 'stub.local',
    },
    storageMedia: {},
    mux: {},
    advanced: {},
    version,
    createdAt: 1767225600000,
    updatedAt: 1767225600000,
  }
}

test('host mock allowlist is exact and restore uses the latest CAS version', async () => {
  let current = settings()
  const updates = []
  const ctx = {
    async call(method, path, body) {
      assert.equal(path, '/api/platform/settings')
      if (method === 'GET') return { status: 200, json: structuredClone(current) }
      assert.equal(method, 'PUT')
      assert.equal(body.expectedVersion, current.version)
      assert.deepEqual(Object.keys(body).sort(), [
        'advanced', 'aiRuntime', 'backendNetwork', 'environment', 'expectedVersion', 'mux', 'storageMedia', 'tool',
      ])
      updates.push(body.backendNetwork.allowedPrivateDestinations)
      current = {
        ...body,
        version: (BigInt(current.version) + 1n).toString(),
        createdAt: current.createdAt,
        updatedAt: current.updatedAt + 1,
      }
      delete current.expectedVersion
      return { status: 200, json: structuredClone(current) }
    },
  }

  const restore = await allowHostMockLoopback(ctx)
  assert.equal(current.backendNetwork.allowedPrivateDestinations, '127.0.0.1')
  assert.deepEqual(updates, ['127.0.0.1'])

  // A later settings write must not make restore reuse the stale version from the first GET.
  current.version = '20'
  await restore()
  assert.equal(current.backendNetwork.allowedPrivateDestinations, 'stub.local')
  assert.deepEqual(updates, ['127.0.0.1', 'stub.local'])
  assert.equal(current.version, '21')
})

test('host mock allowlist restore is idempotent', async () => {
  let current = settings()
  let updateCount = 0
  const ctx = {
    async call(method, path, body) {
      assert.equal(path, '/api/platform/settings')
      if (method === 'GET') return { status: 200, json: structuredClone(current) }
      assert.equal(body.expectedVersion, current.version)
      updateCount++
      current = {
        ...body,
        version: (BigInt(current.version) + 1n).toString(),
        createdAt: current.createdAt,
        updatedAt: current.updatedAt + 1,
      }
      delete current.expectedVersion
      return { status: 200, json: structuredClone(current) }
    },
  }

  const restore = await allowHostMockLoopback(ctx)
  await restore()
  await restore()
  assert.equal(current.backendNetwork.allowedPrivateDestinations, 'stub.local')
  assert.equal(updateCount, 2)
})
