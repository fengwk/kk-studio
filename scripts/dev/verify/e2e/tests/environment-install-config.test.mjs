import assert from 'node:assert/strict'
import test from 'node:test'
import { problemError } from './fixtures/problem.mjs'

import {
  assertExpiresNearThirtyMinutes,
  assertUninstallScript,
} from '../cases/environment-install-config.mjs'
import {
  assertDaemonConfig,
  daemonConfigFixture,
  environmentCreateBody,
} from '../lib/fixtures.mjs'
import { ALL_CASES, getCase } from '../run-matrix.mjs'
import { httpJsonAnonymous, setStudioCookie } from '../lib/http.mjs'

const CASE_ID = 'environment.card_config_cas_roundtrip'
const SCRIPT_CASE_ID = 'environment.bind_code_install_scripts'
const ENVIRONMENT_ID = '00000000-0000-4000-8000-000000000def'

test('anonymous HTTP helper sends Origin without inheriting a Studio session cookie', async (t) => {
  // Test intent: prove the CLI bind client sends the required Origin but never sends the E2E login cookie.
  const baseUrl = 'https://anonymous-bind-helper.invalid'
  setStudioCookie(baseUrl, 'studio_session=synthetic-cookie')
  const originalFetch = globalThis.fetch
  let sentRequest
  globalThis.fetch = async (url, init) => {
    sentRequest = { url: String(url), headers: new Headers(init.headers), body: init.body }
    return new Response('{"ok":true}', { status: 200, headers: { 'content-type': 'application/json' } })
  }
  t.after(() => { globalThis.fetch = originalFetch })

  const body = { environmentId: ENVIRONMENT_ID, bindCode: 'synthetic-bind-code' }
  const result = await httpJsonAnonymous(baseUrl, 'POST', '/api/daemon/bind', body)
  assert.equal(result.status, 200)
  assert.deepEqual(result.json, { ok: true })
  assert.equal(sentRequest.url, `${baseUrl}/api/daemon/bind`)
  assert.equal(sentRequest.headers.get('origin'), baseUrl)
  assert.equal(sentRequest.headers.has('cookie'), false)
  assert.deepEqual(JSON.parse(sentRequest.body), body)
})

function scriptHeaders() {
  return new Headers({
    'content-type': 'text/plain;charset=UTF-8',
    'cache-control': 'no-store',
    'x-content-type-options': 'nosniff',
  })
}

test('environment card-config case is a free L1 matrix case', () => {
  const caseDef = getCase(CASE_ID)
  assert.ok(caseDef, `case ${CASE_ID} should be found via getCase`)
  assert.ok(ALL_CASES.some((item) => item.id === CASE_ID))
  assert.equal(caseDef.level, 'L1')
  assert.deepEqual(Array.from(caseDef.requires), [])
})

test('canonical daemon config has exactly the expected fields', () => {
  // Test intent: reject unknown daemon config fields in the shared round-trip assertion.
  const config = daemonConfigFixture()
  assert.deepEqual(config.builtinAgentsMdPaths, ['~/.agents/AGENTS.md'])
  assert.doesNotThrow(() => assertDaemonConfig(config))
  assert.doesNotThrow(() => assertDaemonConfig(daemonConfigFixture({ builtinAgentsMdPaths: [] })))
  assert.throws(() => assertDaemonConfig({ ...config, unknownField: null }), /daemonConfig/)
})

test('environment card-config case exercises CAS persistence, version advance and hard rejection', async () => {
  // Test intent: recorder proves the matrix case executes version conflict, writes, rejects invalid data and cleans up.
  const environmentId = '00000000-0000-4000-8000-000000000abc'
  let version = '0'
  let note = null
  let saved = null
  let archivedAt = null
  let deleted = false
  const requests = []
  const ctx = {
    async call(method, path, body) {
      requests.push({ method, path, body })
      if (method === 'POST' && path === '/api/platform/environments') {
        assert.deepEqual(Object.keys(body).sort(), ['daemonConfig', 'name', 'note'])
        note = body.note
        saved = body.daemonConfig
        return { json: { id: environmentId, name: body.name, note, relayOnly: false, daemonConfig: saved, version, archivedAt } }
      }
      if (method === 'PUT' && path === `/api/platform/environments/${environmentId}`) {
        if (body.expectedVersion !== version) throw problemError(409, 'version_conflict', 'version conflict', path)
        assert.equal(body.relayOnly, false, 'Environment PUT must carry relayOnly')
        const config = body.daemonConfig
        if (
          !Object.hasOwn(body, 'daemonConfig')
          || !Object.hasOwn(body, 'note')
          || !Object.hasOwn(body, 'relayOnly')
          || Object.keys(body).some((key) => !['expectedVersion', 'note', 'relayOnly', 'daemonConfig'].includes(key))
          || config == null
          || typeof config !== 'object'
          || Array.isArray(config)
          || Object.keys(config).some((key) => !['bashExecutable', 'lsp', 'proxyUrl', 'builtinAgentsMdPaths', 'localAgent'].includes(key))
          || !Array.isArray(config.builtinAgentsMdPaths)
          || (config.lsp != null && Object.values(config.lsp.servers).some((server) => !Array.isArray(server.extensions) || server.extensions.length === 0))
        ) {
          throw problemError(400, 'validation', 'environment daemonConfig is invalid', path)
        }
        assert.deepEqual(Object.keys(body).sort(), ['daemonConfig', 'expectedVersion', 'note', 'relayOnly'])
        note = body.note
        saved = config
        version = String(BigInt(version) + 1n)
        return { json: { id: environmentId, note, relayOnly: false, daemonConfig: saved, version } }
      }
      if (method === 'GET' && path === `/api/platform/environments/${environmentId}`) {
        return { json: { id: environmentId, note, relayOnly: false, daemonConfig: saved, version, archivedAt } }
      }
      if (method === 'POST' && path === `/api/platform/environments/${environmentId}/archive`) {
        assert.equal(body.expectedVersion, version)
        archivedAt = 1
        version = String(BigInt(version) + 1n)
        return { json: null }
      }
      if (method === 'DELETE' && path.startsWith(`/api/platform/environments/${environmentId}?`)) {
        assert.ok(path.includes(`expectedVersion=${version}`))
        if (!archivedAt) throw problemError(409, 'conflict', 'Environment is not archived', path, 'ENVIRONMENT_NOT_ARCHIVED')
        deleted = true
        return { json: null }
      }
      assert.fail(`unexpected call ${method} ${path}`)
    },
  }

  await getCase(CASE_ID).run(ctx)
  assert.equal(version, '3')
  assert.equal(note, 'e2e environment note')
  assert.equal(saved.lsp.servers.jdtls.command[0], '/usr/bin/jdtls')
  assert.equal(deleted, true)
  assert.equal(requests.filter((request) => request.method === 'POST' && request.path === '/api/platform/environments').length, 1)
})

test('environment install-script case is a free L1 case using bind-codes and OS-only script queries', () => {
  const caseDef = getCase(SCRIPT_CASE_ID)
  assert.ok(caseDef, `case ${SCRIPT_CASE_ID} should be found via getCase`)
  assert.ok(ALL_CASES.some((item) => item.id === SCRIPT_CASE_ID))
  assert.equal(caseDef.level, 'L1')
  assert.deepEqual(Array.from(caseDef.requires), [])
  assert.match(caseDef.docs, /bind-codes/)
  assert.match(caseDef.docs, /30 分钟有效/)
  assert.match(caseDef.docs, /官方版本化安装器包装脚本/)
  assert.match(caseDef.docs, /Studio origin/)
  assert.match(caseDef.docs, /POST \/api\/daemon\/bind/)
  assert.match(caseDef.docs, /BIND_CODE_INVALID/)
  assert.match(caseDef.docs, /uninstall-script/)
  assert.doesNotMatch(caseDef.docs, /install-codes|rotate-token/)
})

test('environment install case verifies binding codes and official OS installer scripts without executing or recording secrets', async () => {
  // Test intent: model the new install flow while ensuring bind codes never enter script downloads or artifacts.
  let version = '0'
  let savedConfig
  let note
  let deleted = false
  let archivedAt = null
  let issueCount = 0
  let pendingCode = null
  const calls = []
  const anonymousCalls = []
  const secrets = []
  const card = { id: ENVIRONMENT_ID, name: 'fixture', note: null, relayOnly: false, daemonConfig: daemonConfigFixture(), version }
  const ctx = {
    baseUrl: 'https://studio-context.example.test:18443/some/path',
    writeArtifact(name, content) { secrets.push({ name, content: String(content) }) },
    async call(method, path, body) {
      calls.push({ method, path, body })
      const environmentPath = `/api/platform/environments/${ENVIRONMENT_ID}`
      if (method === 'POST' && path === '/api/platform/environments') {
        note = body.note
        savedConfig = body.daemonConfig
        card.name = body.name
        card.note = note
        card.daemonConfig = savedConfig
        return { json: { ...card, version, id: ENVIRONMENT_ID } }
      }
      if (method === 'PUT' && path === environmentPath) {
        if (body.expectedVersion !== version) throw problemError(409, 'version_conflict', 'version conflict', path)
        assert.equal(typeof body.relayOnly, 'boolean', 'Environment PUT must carry relayOnly')
        savedConfig = body.daemonConfig
        note = body.note
        version = String(BigInt(version) + 1n)
        card.note = note
        card.relayOnly = body.relayOnly
        card.daemonConfig = savedConfig
        card.version = version
        return { json: { ...card } }
      }
      if (method === 'POST' && path === `${environmentPath}/bind-codes`) {
        if (body.expectedVersion !== version) throw problemError(409, 'version_conflict', 'version conflict', path)
        pendingCode = `synthetic-bind-code-${++issueCount}`
        return {
          json: { code: pendingCode, expiresAt: Date.now() + 1_800_000 },
          headers: new Headers({ 'cache-control': 'no-store' }),
        }
      }
      if (method === 'GET' && path === environmentPath) return { json: { ...card, version, archivedAt } }
      if (method === 'GET' && path.startsWith(`${environmentPath}/install-script`)) {
        const url = new URL(path, 'http://matrix.local')
        const os = url.searchParams.get('os')
        if (!os || !['linux', 'windows', 'macos'].includes(os)) throw problemError(400, 'validation', 'invalid os', path)
        const origin = new URL(ctx.baseUrl).origin
        const release = '3.0.3'
        const installer = `https://raw.githubusercontent.com/fengwk/kk-studio/v${release}/scripts/daemon/install.${os === 'windows' ? 'ps1' : 'sh'}`
        const json = os === 'windows'
          ? `Invoke-WebRequest -UseBasicParsing -Uri '${installer}' -OutFile $installer\n& powershell -NoProfile -ExecutionPolicy Bypass -File $installer -Command install -EnvironmentId '${ENVIRONMENT_ID}' -Version '${release}' -Studio '${origin}'\n`
          : `curl -q -fsSL '${installer}' -o "$stage/install.sh"\nbash "$stage/install.sh" install --env '${ENVIRONMENT_ID}' --version '${release}' --studio '${origin}'\n`
        return { json, headers: scriptHeaders() }
      }
      if (method === 'GET' && path.startsWith(`${environmentPath}/uninstall-script`)) {
        const url = new URL(path, 'http://matrix.local')
        const os = url.searchParams.get('os')
        if (!os || !['linux', 'windows', 'macos'].includes(os)) throw problemError(400, 'validation', 'invalid os', path)
        return { json: `uninstall ${ENVIRONMENT_ID}\n`, headers: scriptHeaders() }
      }
      if (method === 'POST' && path === `${environmentPath}/archive`) {
        assert.equal(body.expectedVersion, version)
        archivedAt = 1
        version = String(BigInt(version) + 1n)
        return { json: null }
      }
      if (method === 'DELETE' && path.startsWith(`${environmentPath}?`)) {
        assert.equal(new URL(path, 'http://matrix.local').searchParams.get('expectedVersion'), version)
        assert.ok(archivedAt, 'active Environment must be archived before deletion')
        deleted = true
        return { json: null }
      }
      assert.fail(`unexpected call ${method} ${path}`)
    },
    async callAnonymous(method, path, body) {
      anonymousCalls.push({ method, path, body })
      assert.equal(method, 'POST')
      assert.equal(path, '/api/daemon/bind')
      assert.deepEqual(Object.keys(body).sort(), ['bindCode', 'environmentId'])
      if (body.bindCode === pendingCode) {
        pendingCode = null
        version = String(BigInt(version) + 1n)
        return {
          status: 200,
          json: {
            environmentId: ENVIRONMENT_ID,
            environmentName: card.name,
            daemonToken: 'synthetic-daemon-token',
            studioPublicKey: Buffer.alloc(32, 7).toString('base64'),
          },
          headers: new Headers({ 'cache-control': 'no-store' }),
        }
      }
      throw problemError(401, 'BIND_CODE_INVALID', 'invalid bind code', path)
    },
  }

  await getCase(SCRIPT_CASE_ID).run(ctx)
  assert.equal(issueCount, 2, 'case must test original and replacement bind codes')
  assert.deepEqual(anonymousCalls.map(({ body }) => body), [
    { environmentId: ENVIRONMENT_ID, bindCode: 'synthetic-bind-code-1' },
    { environmentId: ENVIRONMENT_ID, bindCode: 'synthetic-bind-code-2' },
    { environmentId: ENVIRONMENT_ID, bindCode: 'synthetic-bind-code-2' },
  ], 'case must reject the replaced code, redeem the replacement, then reject replay')
  assert.equal(version, '2')
  assert.equal(deleted, true)
  assert.deepEqual(secrets, [], 'case must not write code, script or credential artifacts')
  assert.equal(calls.filter((call) => call.path.endsWith('/bind-codes')).length, 2)
  assert.equal(calls.filter((call) => call.path.includes('/install-script?')).length, 4, 'query calls cover invalid OS and three supported OS values')
  assert.ok(calls.some((call) => call.path.endsWith('/install-script')), 'case must test missing OS')
  assert.equal(calls.filter((call) => call.path.includes('/uninstall-script?')).length, 4)
  for (const call of calls.filter((entry) => entry.path.includes('/install-script?'))) {
    assert.doesNotMatch(call.path, /code=|operatingSystem=/, 'script downloads must not send a bind code or legacy OS query')
  }
  assert.equal(calls.some((call) => call.path.endsWith('/install-codes') || call.path.endsWith('/rotate-token')), false)
  assert.equal(calls.some((call) => call.method === 'POST' && call.path === '/api/daemon/bind'), false, 'bind must use the explicit anonymous transport')
})

test('uninstall script assertion checks card identity and excludes secrets', () => {
  // Test intent: detect card mismatch and leakage from scripts generated for each OS.
  const options = {
    environmentId: ENVIRONMENT_ID,
    secrets: ['synthetic-bind-code', 'card note', 'https://studio.example.com'],
  }
  assert.doesNotThrow(() => assertUninstallScript(`uninstall ${ENVIRONMENT_ID}`, { ...options, operatingSystem: 'linux' }))
  assert.throws(() => assertUninstallScript('uninstall wrong-card', { ...options, operatingSystem: 'linux' }), /card UUID/)
  assert.throws(() => assertUninstallScript(`uninstall ${ENVIRONMENT_ID} synthetic-bind-code`, { ...options, operatingSystem: 'linux' }), /secrets/)
})

test('bind code expiry wire value is a thirty-minute epoch-millisecond integer', () => {
  // Test intent: use the real wire unit (epoch milliseconds), not seconds or arbitrary dates.
  const issuedAtMs = 1_700_000_000_000
  assert.doesNotThrow(() => assertExpiresNearThirtyMinutes(issuedAtMs + 1_800_000, issuedAtMs))
  assert.doesNotThrow(() => assertExpiresNearThirtyMinutes(issuedAtMs + 1_770_000, issuedAtMs))
  assert.doesNotThrow(() => assertExpiresNearThirtyMinutes(issuedAtMs + 1_830_000, issuedAtMs))
  assert.throws(() => assertExpiresNearThirtyMinutes(issuedAtMs / 1000 + 1800, issuedAtMs), /expire about thirty minutes/)
  assert.throws(() => assertExpiresNearThirtyMinutes(issuedAtMs + 1_800_000.5, issuedAtMs), /invalid epoch-millisecond/)
  for (const invalid of [undefined, null, 'not-a-time', -1, Number.NaN, Number.POSITIVE_INFINITY]) {
    assert.throws(() => assertExpiresNearThirtyMinutes(invalid, issuedAtMs), /invalid epoch-millisecond/)
  }
})
