import assert from 'node:assert/strict'
import test from 'node:test'

import { createChatSpace, createChatSpaceSession } from '../lib/harness.mjs'
import { cid, HttpError } from '../lib/http.mjs'
import { resolveSessionPlacement } from '../ui/chat-space-helpers.mjs'

const cwdProblem = { reason: 'CWD_PROBE_FAILED', detail: 'Could not check the working directory' }

test('fixture reports the failed ChatSpace mutation before reading IDs or sending the next request', async () => {
  // UI wraps a problem response as status/json; the API client may throw that same response.
  const spaceId = cid()
  const agentId = cid()
  const environmentId = cid()
  const mutations = [
    ['POST', '/api/chat-spaces'],
    ['PUT', `/api/chat-spaces/${spaceId}/agents/${agentId}`],
    ['PUT', `/api/chat-spaces/${spaceId}/environments/${environmentId}`],
    ['POST', `/api/chat-spaces/${spaceId}/sessions`],
  ]
  for (const [index, [failedMethod, failedPath]] of mutations.entries()) {
    const requests = []
    const ctx = {
      async request(path, { method }) {
        requests.push([method, path])
        if (path !== failedPath) return { status: 204, json: null }
        if (index === 0) throw new HttpError(409, JSON.stringify(cwdProblem), path)
        return { status: 409, json: cwdProblem }
      },
    }
    const creation = index === 0 ? createChatSpace(ctx, { title: 'Fixture' })
      : createChatSpaceSession(ctx, spaceId, { title: 'Fixture', cwd: '/workspace', agentId, environmentId, idempotencyKey: cid() })
    await assert.rejects(creation, { message: `${failedMethod} ${failedPath} failed: HTTP 409: ${JSON.stringify(cwdProblem)}` })
    assert.deepEqual(requests, index === 0 ? mutations.slice(0, 1) : mutations.slice(1, index + 1))
  }
})

test('local browser fixtures use the runner-owned workspace on its named READY Daemon', async (t) => {
  // Another READY Environment and the login home are not valid substitutes for the runner-owned pair.
  const original = process.env
  t.after(() => { process.env = original })
  process.env = { ...original, DAEMON_ENV_ROOT: '/workspace/e2e', DAEMON_ENV_NAME: 'runner-daemon' }
  const ready = { id: cid(), ready: true, status: 'READY', statusExpiresAt: 1, homeDirectory: '/login-home' }
  const unrelated = { ...ready, name: 'another-daemon' }
  const environment = { ...ready, id: cid(), name: 'runner-daemon' }
  const ctx = { call: async () => ({ status: 200, json: [unrelated, environment] }) }
  assert.deepEqual(await resolveSessionPlacement(ctx), { environmentId: environment.id, cwd: '/workspace/e2e', environment })
  await assert.rejects(resolveSessionPlacement({ call: async () => ({ status: 200, json: [unrelated] }) }), /runner-daemon must be READY/)
})
