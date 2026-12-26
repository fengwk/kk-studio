/** Permanent guards for E2E native card binding and kk-cli startup. */

import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { mkdtempSync, rmSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'

import { REPOSITORY_ROOT, readText } from '../../../tests/support/shell.mjs'

const E2E_ROOT = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/e2e')
const LIB = path.join(E2E_ROOT, 'lib.sh')
const CODE_ISSUER = path.join(E2E_ROOT, 'lib/issue-bind-code.mjs')
const CARD_ID = '11111111-1111-1111-1111-111111111111'

function withTempDir(body) {
  const directory = mkdtempSync(path.join(tmpdir(), 'kk-cli-e2e-card-'))
  try {
    return body(directory)
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
}

test('test intent: E2E bootstrap binds a UUID card and starts it with kk-cli', () => {
  const lib = readText(LIB)
  const start = lib.slice(lib.indexOf('start_daemon() {'), lib.indexOf('\nensure_stack()'))
  assert.ok(lib.includes('DAEMON_BINARY=${DAEMON_BINARY:-"$DAEMON_DIST/kk-cli"}'))
  assert.ok(lib.includes('DAEMON_ENVIRONMENT_ID=${DAEMON_ENVIRONMENT_ID:-' + CARD_ID + '}'))
  assert.ok(start.includes('issue-bind-code.mjs'))
  assert.ok(start.includes('daemon bind --studio "$BACKEND_URL" --env "$DAEMON_ENVIRONMENT_ID"'))
  assert.ok(start.includes('daemon start "$DAEMON_ENVIRONMENT_ID" --card-root "$DAEMON_CARD_ROOT"'))
})

test('Daemon environment default name has one source and help describes card ID relation', async () => {
  // ui-smoke and run-matrix share one default name; DAEMON_ENVIRONMENT_ID is not derived from it.
  const { DEFAULT_DAEMON_ENV_NAME } = await import('../lib/fixtures.mjs')
  const { parseArgs: parseMatrixArgs } = await import('../run-matrix.mjs')
  const { parseArgs: parseUiSmokeArgs } = await import('../ui-smoke.mjs')
  assert.equal(DEFAULT_DAEMON_ENV_NAME, 'tool-e2e')
  assert.equal(parseMatrixArgs([]).daemonEnv, DEFAULT_DAEMON_ENV_NAME)
  assert.equal(parseUiSmokeArgs([]).daemonEnv, DEFAULT_DAEMON_ENV_NAME)

  const lib = readText(LIB)
  assert.ok(!lib.includes(':-tool-e2e'), 'lib.sh must read the shared default instead of repeating the literal')
  const sourced = spawnSync('bash', ['-c', `source "${LIB}" >/dev/null && printf '%s' "$DAEMON_ENV_NAME"`], {
    env: { ...process.env, DAEMON_ENV_NAME: '' },
    encoding: 'utf8',
  })
  assert.equal(sourced.status, 0, sourced.stderr)
  assert.equal(sourced.stdout, DEFAULT_DAEMON_ENV_NAME)

  const runSh = readText(path.join(E2E_ROOT, 'run.sh'))
  const usageBlock = runSh.slice(runSh.indexOf('Options:'), runSh.indexOf('\nEOF'))
  assert.ok(!usageBlock.includes('DAEMON_ENVIRONMENT_NAME'), 'help must drop the unread DAEMON_ENVIRONMENT_NAME variable')
  assert.ok(usageBlock.includes('DAEMON_ENV_NAME') && usageBlock.includes('DAEMON_ENVIRONMENT_ID'))
  assert.ok(usageBlock.includes('Not derived from DAEMON_ENV_NAME'))
})

test('test intent: bind-code issuance authenticates the owner request and returns only the one-time code', async (t) => {
  const requests = []
  const server = createServer(async (request, response) => {
    let body = ''
    for await (const chunk of request) body += chunk
    requests.push({ method: request.method, url: request.url, cookie: request.headers.cookie, origin: request.headers.origin, body })
    response.setHeader('content-type', 'application/json')
    if (request.method === 'GET') {
      response.end(JSON.stringify({ id: CARD_ID, version: '7' }))
      return
    }
    response.end(JSON.stringify({ code: 'one-time-code-for-test', expiresAt: 'later' }))
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  t.after(() => new Promise((resolve) => server.close(resolve)))
  const origin = `http://127.0.0.1:${server.address().port}`
  const cookie = 'studio_session=fixture-session-value'
  const child = spawn(process.execPath, [CODE_ISSUER, '--studio', origin, '--env', CARD_ID])
  let stdout = ''
  let stderr = ''
  child.stdout.setEncoding('utf8').on('data', (chunk) => { stdout += chunk })
  child.stderr.setEncoding('utf8').on('data', (chunk) => { stderr += chunk })
  child.stdin.end(`${cookie}\n`)
  const status = await new Promise((resolve, reject) => {
    child.once('error', reject)
    child.once('close', resolve)
  })
  assert.equal(status, 0, stderr)
  assert.equal(stdout, 'one-time-code-for-test\n')
  assert.ok(!stderr.includes(cookie))
  assert.deepEqual(requests.map(({ method, url }) => [method, url]), [
    ['GET', `/api/platform/environments/${CARD_ID}`],
    ['POST', `/api/platform/environments/${CARD_ID}/bind-codes`],
  ])
  for (const request of requests) {
    assert.equal(request.cookie, cookie)
    assert.equal(request.origin, origin)
  }
  assert.deepEqual(JSON.parse(requests[1].body), { expectedVersion: '7' })
})

test('test intent: bind-code helper rejects non-UUID selectors before a request', () => {
  const result = spawnSync(process.execPath, [CODE_ISSUER, '--studio', 'http://127.0.0.1:8080', '--env', 'docker-reliability'], {
    input: 'studio_session=fixture-session-value\n', encoding: 'utf8',
  })
  assert.notEqual(result.status, 0)
  assert.match(result.stderr, /canonical Environment UUID/)
  assert.equal(result.stdout, '')
})
