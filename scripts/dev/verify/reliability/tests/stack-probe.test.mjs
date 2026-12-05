/** The reliability stack shell reads Docker and API responses through stack-probe.mjs. */

import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import path from 'node:path'
import test from 'node:test'

import { REPOSITORY_ROOT } from '../../../tests/support/shell.mjs'

const PROBE = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/reliability/stack-probe.mjs')
const probe = (args, input, env = {}) =>
  spawnSync(process.execPath, [PROBE, ...args], {
    input: typeof input === 'string' ? input : JSON.stringify(input),
    encoding: 'utf8',
    env: { ...process.env, ...env },
  })
const workspace = { Type: 'volume', Destination: '/workspace', Name: 'vol', RW: true }
const cardRoot = '/host/private/card-store'
const cardMount = {
  Type: 'bind', Source: cardRoot, Destination: '/workspace/.kk-studio/environments', RW: true,
}
const validatedCardEnv = { RELIABILITY_CARD_ROOT_VALIDATED: 'true', RELIABILITY_CARD_ROOT: cardRoot }

test('test intent: environment readiness needs READY and ready=true', () => {
  const rows = (row) => [{ name: 'env', ...row }]
  assert.equal(probe(['environment-ready', 'env'], rows({ status: 'READY', ready: true })).status, 0)
  assert.equal(probe(['environment-ready', 'env'], rows({ status: 'READY', ready: false })).status, 1)
  assert.equal(probe(['environment-ready', 'missing'], rows({ status: 'READY', ready: true })).status, 1)
})

test('test intent: environment status is printed with Python-style scalars and a missing one fails', () => {
  const ok = probe(['environment-status', 'env'], [{ name: 'env', status: 'READY', ready: true }])
  assert.equal(ok.stdout, 'environment=env status=READY ready=True\n')
  const missing = probe(['environment-status', 'env'], [])
  assert.equal(missing.status, 1)
  assert.equal(missing.stderr, 'environment not found: env\n')
})

test('test intent: the daemon workspace is exactly one named volume', () => {
  assert.equal(probe(['workspace-volume'], [{ Mounts: [workspace] }]).stdout, 'vol\n')
  for (const mounts of [[], [workspace, workspace], [{ ...workspace, Name: '' }]]) {
    assert.equal(probe(['workspace-volume'], [{ Mounts: mounts }]).status, 1)
  }
})

test('test intent: daemon mount guard allows only its validated card bind and named workspace volume', () => {
  const valid = probe(['daemon-mount'], [{ Mounts: [workspace, cardMount] }], validatedCardEnv)
  assert.equal(valid.stdout, 'daemon_mount=volume:/workspace bind:/workspace/.kk-studio/environments writable=true\n')
  const failure = (mounts, env = validatedCardEnv) => probe(['daemon-mount'], [{ Mounts: mounts }], env).stderr
  assert.equal(failure([workspace, cardMount], {}), 'reliability native card root was not validated before inspecting mounts\n')
  assert.equal(failure([workspace, { ...cardMount, Source: '/other/cards' }]), 'daemon card bind does not match the validated native card root and target\n')
  assert.equal(failure([workspace, { ...cardMount, Destination: '/other' }]), 'daemon card bind does not match the validated native card root and target\n')
  assert.equal(failure([workspace, { ...cardMount, RW: false }]), 'daemon native card bind must be writable for its per-card lock\n')
  assert.match(failure([workspace, cardMount, { ...cardMount, Source: '/extra' }]), /expected one workspace volume and one validated card bind, found 3 mounts/)
  assert.equal(failure([{ ...workspace, Name: '' }, cardMount]), 'daemon workspace must be a named volume mounted at /workspace\n')
  assert.equal(failure([{ ...workspace, RW: false }, cardMount]), 'daemon workspace volume is not writable\n')
})

test('test intent: compose status accepts an array, a single object or NDJSON, sorted by service', () => {
  const rows = [
    { Service: 'b', State: 'running', Health: 'healthy' },
    { Service: 'a', State: 'exited' },
  ]
  const expected = 'service=a state=exited health=-\nservice=b state=running health=healthy\n'
  assert.equal(probe(['compose-status'], rows).stdout, expected)
  assert.equal(probe(['compose-status'], rows.map((row) => JSON.stringify(row)).join('\n')).stdout, expected)
  assert.equal(probe(['compose-status'], rows[1]).stdout, 'service=a state=exited health=-\n')
  assert.equal(probe(['compose-status'], '  ').stdout, 'no reliability containers\n')
})

test('test intent: unknown commands fail before parsing input, while malformed NDJSON fails on parsing', () => {
  const unknown = probe(['unknown'], 'not json')
  assert.equal(unknown.status, 2)
  assert.equal(unknown.stdout, '')
  assert.equal(unknown.stderr, 'unknown probe: unknown\n')
  const malformed = probe(['compose-status'], '{"Service":"a"}\ninvalid')
  assert.equal(malformed.status, 1)
  assert.equal(malformed.stdout, '')
  assert.notEqual(malformed.stderr, '')
})
