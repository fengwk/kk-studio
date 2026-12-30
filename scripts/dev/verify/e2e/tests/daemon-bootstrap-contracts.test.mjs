/** Permanent guards for E2E native card binding and kk-cli startup. */

import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createServer } from 'node:http'
import path from 'node:path'
import test from 'node:test'

import { REPOSITORY_ROOT, readText } from '../../../tests/support/shell.mjs'

const E2E_ROOT = path.join(REPOSITORY_ROOT, 'scripts/dev/verify/e2e')
const LIB = path.join(E2E_ROOT, 'lib.sh')
const CODE_ISSUER = path.join(E2E_ROOT, 'lib/issue-bind-code.mjs')
const STACK_BIND = path.join(E2E_ROOT, 'lib/stack-bind.mjs')
const JSON_PROBE = path.join(E2E_ROOT, 'lib/json-probe.mjs')
const CARD_ID = '9007199254740993'
const DEPLOYMENT_ID = '1b6cee51-4788-44d0-8ace-0be8f039ed61'
const SELECTOR = `${DEPLOYMENT_ID}.${CARD_ID}`
const COOKIE = 'studio_session=fixture-session-value'

async function runNode(argv, input = '') {
  const child = spawn(process.execPath, argv)
  let stdout = ''
  let stderr = ''
  child.stdout.setEncoding('utf8').on('data', (chunk) => { stdout += chunk })
  child.stderr.setEncoding('utf8').on('data', (chunk) => { stderr += chunk })
  child.stdin.end(input)
  const status = await new Promise((resolve, reject) => {
    child.once('error', reject)
    child.once('close', resolve)
  })
  return { status, stdout, stderr }
}

test('E2E bootstrap selects the authenticated deployment before resolving the local card', () => {
  const lib = readText(LIB)
  const start = lib.slice(lib.indexOf('start_daemon() {'), lib.indexOf('\nensure_stack()'))
  assert.ok(lib.includes('DAEMON_BINARY=${DAEMON_BINARY:-"$DAEMON_DIST/kk-cli"}'))
  assert.ok(lib.includes('DAEMON_ENVIRONMENT_ID=${DAEMON_ENVIRONMENT_ID:-30}'))
  assert.ok(start.includes('"$BACKEND_URL/api/auth/deployment"'))
  assert.ok(start.includes('environment-selector "$DAEMON_ENVIRONMENT_ID"'))
  assert.ok(start.includes('[ ! -d "$DAEMON_CARD_ROOT/$selector" ]'))
  assert.match(start, /issue-bind-code\.mjs"[^\n]*--environment-id "\$DAEMON_ENVIRONMENT_ID"/)
  assert.ok(start.includes('daemon bind --studio "$BACKEND_URL" --env "$selector" --card-root "$DAEMON_CARD_ROOT"'))
  assert.ok(start.includes('daemon start "$selector" --card-root "$DAEMON_CARD_ROOT"'))

  const result = spawnSync(process.execPath, [JSON_PROBE, 'environment-selector', CARD_ID], {
    input: JSON.stringify({ deploymentId: DEPLOYMENT_ID }), encoding: 'utf8',
  })
  assert.equal(result.status, 0, result.stderr)
  assert.equal(result.stdout, `${SELECTOR}\n`)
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
  const { status, stdout, stderr } = await runNode([CODE_ISSUER, '--studio', origin, '--environment-id', CARD_ID], `${COOKIE}\n`)
  assert.equal(status, 0, stderr)
  assert.equal(stdout, 'one-time-code-for-test\n')
  assert.ok(!stderr.includes(COOKIE))
  assert.deepEqual(requests.map(({ method, url }) => [method, url]), [
    ['GET', `/api/platform/environments/${CARD_ID}`],
    ['POST', `/api/platform/environments/${CARD_ID}/bind-codes`],
  ])
  for (const request of requests) {
    assert.equal(request.cookie, COOKIE)
    assert.equal(request.origin, origin)
  }
  assert.deepEqual(JSON.parse(requests[1].body), { expectedVersion: '7' })
})

test('bind-code helper rejects malformed numbers and complete selectors before a request', () => {
  for (const id of [DEPLOYMENT_ID, SELECTOR, '01', '0', '1\n', '9223372036854775808']) {
    const result = spawnSync(process.execPath, [CODE_ISSUER, '--studio', 'http://127.0.0.1:0', '--environment-id', id], {
      input: `${COOKIE}\n`, encoding: 'utf8',
    })
    assert.equal(result.status, 1)
    assert.match(result.stderr, /canonical positive int64 Environment ID/)
    assert.equal(result.stdout, '')
  }
})

test('Z0 discovers the deployment and decimal card, then issues a code using only the decimal ID', async (t) => {
  const calls = []
  const environmentRoute = '/api/platform/environments'
  const routes = new Map([
    ['GET /api/auth/deployment', { deploymentId: DEPLOYMENT_ID }],
    [`GET ${environmentRoute}`, []],
    [`POST ${environmentRoute}`, { id: CARD_ID, name: 'smoke-card' }],
    [`GET ${environmentRoute}/${CARD_ID}`, { id: CARD_ID, version: '0' }],
    [`POST ${environmentRoute}/${CARD_ID}/bind-codes`, { code: 'fixture-once' }],
  ])
  const server = createServer(async (request, response) => {
    let body = ''
    for await (const chunk of request) body += chunk
    const key = `${request.method} ${request.url}`
    calls.push({ key, cookie: request.headers.cookie, body })
    response.setHeader('Content-Type', 'application/json')
    if (key === 'POST /api/auth/login') {
      response.setHeader('Set-Cookie', `${COOKIE}; HttpOnly; Path=/`)
      response.end('{}')
    } else if (request.headers.cookie === COOKIE && routes.has(key)) {
      response.end(JSON.stringify(routes.get(key)))
    } else {
      response.writeHead(400).end('{}')
    }
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  t.after(() => new Promise((resolve) => server.close(resolve)))
  const origin = `http://127.0.0.1:${server.address().port}`
  const selected = await runNode([STACK_BIND, 'environment', origin, 'smoke-card'])
  assert.equal(selected.status, 0, selected.stderr)
  assert.equal(selected.stdout, `${SELECTOR}\n`)
  const code = await runNode([STACK_BIND, 'code', origin, CARD_ID])
  assert.equal(code.status, 0, code.stderr)
  assert.equal(code.stdout, 'fixture-once\n')
  const invalid = await runNode([STACK_BIND, 'code', origin, SELECTOR])
  assert.equal(invalid.status, 1)
  assert.equal(invalid.stdout, '')
  assert.deepEqual(calls.map(({ key }) => key), [
    'POST /api/auth/login', 'GET /api/auth/deployment', `GET ${environmentRoute}`, `POST ${environmentRoute}`,
    'POST /api/auth/login', `GET ${environmentRoute}/${CARD_ID}`, `POST ${environmentRoute}/${CARD_ID}/bind-codes`,
  ])
  assert.deepEqual(JSON.parse(calls[3].body), { name: 'smoke-card', daemonConfig: {} })
  assert.deepEqual(JSON.parse(calls[6].body), { expectedVersion: '0' })
})
