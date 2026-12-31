import assert from 'node:assert/strict'
import test from 'node:test'
import { readFileSync } from 'node:fs'
import { problemError } from './fixtures/problem.mjs'

import {
  assertExpiresNearThirtyMinutes,
  assertUninstallScript,
} from '../cases/environment-install-config.mjs'
import { ALL_CASES, getCase } from '../run-matrix.mjs'
import { httpJsonAnonymous, setStudioCookie } from '../lib/http.mjs'

const CASE_ID = 'environment.card_config_cas_roundtrip'
const SCRIPT_CASE_ID = 'environment.bind_code_install_scripts'
const ENVIRONMENT_ID = '9007199254740993'
const DEPLOYMENT_ID = '1b6cee51-4788-44d0-8ace-0be8f039ed61'
const SELECTOR = `${DEPLOYMENT_ID}.${ENVIRONMENT_ID}`

function wrapperFixture(os, action, origin = '') {
  const windows = os === 'windows'
  const name = windows ? 'environment-install-windows.ps1' : 'environment-install-unix.sh'
  const template = readFileSync(new URL(`../../../../../server/platform/runtime/src/main/resources/fun/fengwk/kkstudio/platform/environment/service/${name}`, import.meta.url), 'utf8')
  const release = '3.0.3'
  const installer = `https://raw.githubusercontent.com/fengwk/kk-studio/v${release}/scripts/daemon/install.${windows ? 'ps1' : 'sh'}`
  const args = windows ? `-Command ${action} -Env $selector` : `${action} --env "$selector"`
  const installArgs = windows ? ` -Version '${release}' -Studio '${origin}'` : ` --version '${release}' --studio '${origin}'`
  const fields = [`'${SELECTOR}'`, `'${installer}'`, args + (action === 'install' ? installArgs : '')]
  return template.replaceAll('%s', () => fields.shift())
}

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

test('MCP secrets belong to the personal server, not the Environment definition', async () => {
  const base = '/api/platform/mcp-servers'
  const env = '/api/platform/environments'
  let server
  const calls = []
  await getCase('environment.mcp_secret_status').run({
    async call(method, path, body) {
      calls.push(`${method} ${path}`)
      if (method === 'POST' && path === base) {
        assert.equal(body.secretPatch.headers.Authorization.operation, 'SET')
        server = { id: '12', name: body.name, version: '0', config: { ...body.config, description: body.config.description.trim() },
          secretConfigured: { 'headers.Authorization': true } }
        return { json: server }
      }
      if (path === `${base}/12`) return { json: server }
      if (method === 'POST') {
        assert.deepEqual(body.daemonConfig, {})
        assert.deepEqual(body.mcpServerIds, ['12'])
      }
      return { json: { id: '13', version: '0', daemonConfig: { builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], localAgent: { maxConcurrentSessions: 4 } },
        skillPackageIds: [], mcpServerIds: ['12'], variables: {} } }
    },
  })
  assert.deepEqual(calls, [`POST ${base}`, `POST ${env}`, `GET ${env}/13`, `GET ${base}/12`,
    `GET ${env}/13`, `DELETE ${env}/13?expectedVersion=0`, `DELETE ${base}/12?expectedVersion=0`])
})

function recordCardConfig({ unexpectedReadField = false } = {}) {
  const configFields = ['bashExecutable', 'proxyUrl', 'builtinAgentsMdPaths', 'localAgent']
  const environmentId = '9007199254740992'
  let version = '0'
  let note = null
  let saved = null
  let deleted = false
  const requests = []
  const ctx = {
    async call(method, path, body) {
      requests.push({ method, path, body })
      if (method === 'POST' && path === '/api/platform/environments') {
        assert.deepEqual(Object.keys(body).sort(), ['daemonConfig', 'name', 'note'])
        assert.deepEqual(Object.keys(body.daemonConfig).sort(), [...configFields].sort())
        note = body.note
        saved = body.daemonConfig
        return { json: { id: environmentId, name: body.name, note, relayOnly: false, daemonConfig: saved, version } }
      }
      if (method === 'PUT' && path === `/api/platform/environments/${environmentId}`) {
        assert.deepEqual(body.mcpServerIds, [], 'every PUT must specify the MCP selection')
        assert.deepEqual(body.skillPackageIds, [], 'every PUT must specify the skill package selection')
        if (body.expectedVersion !== version) throw problemError(409, 'version_conflict', 'version conflict', path)
        assert.equal(body.relayOnly, false, 'Environment PUT must carry relayOnly')
        const config = body.daemonConfig
        if (
          !Object.hasOwn(body, 'daemonConfig')
          || !Object.hasOwn(body, 'note')
          || !Object.hasOwn(body, 'relayOnly')
          || Object.keys(body).some((key) => !['expectedVersion', 'note', 'relayOnly', 'daemonConfig', 'mcpServerIds', 'skillPackageIds'].includes(key))
          || config == null
          || typeof config !== 'object'
          || Array.isArray(config)
          || Object.keys(config).some((key) => !configFields.includes(key))
          || !Array.isArray(config.builtinAgentsMdPaths)
          || !/^https?:\/\//.test(config.proxyUrl)
        ) {
          throw problemError(400, 'validation', 'environment daemonConfig is invalid', path)
        }
        assert.deepEqual(Object.keys(body).sort(), ['daemonConfig', 'expectedVersion', 'mcpServerIds', 'note', 'relayOnly', 'skillPackageIds'])
        note = body.note
        saved = config
        version = String(BigInt(version) + 1n)
        return { json: { id: environmentId, note, relayOnly: false, daemonConfig: saved, version } }
      }
      if (method === 'GET' && path === `/api/platform/environments/${environmentId}`) {
        const daemonConfig = unexpectedReadField ? { ...saved, lsp: null } : saved
        return { json: { id: environmentId, note, relayOnly: false, daemonConfig, version } }
      }
      if (method === 'DELETE' && path.startsWith(`/api/platform/environments/${environmentId}?`)) {
        assert.ok(path.includes(`expectedVersion=${version}`))
        deleted = true
        return { json: null }
      }
      assert.fail(`unexpected call ${method} ${path}`)
    },
  }

  return { ctx, requests, state: () => ({ version, note, saved, deleted }) }
}

test('environment card-config case exercises CAS persistence, version advance and hard rejection', async () => {
  const { ctx, requests, state } = recordCardConfig()
  await getCase(CASE_ID).run(ctx)
  const { version, note, saved, deleted } = state()
  assert.equal(version, '2')
  assert.equal(note, 'e2e environment note')
  assert.deepEqual(saved, {
    bashExecutable: '/bin/bash',
    proxyUrl: 'http://127.0.0.1:7890',
    builtinAgentsMdPaths: [],
    localAgent: { maxConcurrentSessions: 3 },
  })
  assert.ok(requests.some(({ method, body }) => method === 'PUT' && body.daemonConfig?.lsp))
  assert.equal(deleted, true)
  assert.equal(requests.filter((request) => request.method === 'POST' && request.path === '/api/platform/environments').length, 1)
})

test('environment card-config case rejects a stale LSP response field and still cleans up', async () => {
  const { ctx, state } = recordCardConfig({ unexpectedReadField: true })
  await assert.rejects(() => getCase(CASE_ID).run(ctx), { code: 'ERR_ASSERTION', message: /lsp/ })
  assert.equal(state().deleted, true)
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
})

test('environment install case verifies binding codes and official OS installer scripts without executing or recording secrets', async () => {
  // Test intent: model the new install flow while ensuring bind codes never enter script downloads or artifacts.
  let version = '0'
  let savedConfig
  let note
  let deleted = false
  let issueCount = 0
  let pendingCode = null
  const calls = []
  const anonymousCalls = []
  const secrets = []
  const card = {
    id: ENVIRONMENT_ID, name: 'fixture', note: null, relayOnly: false, daemonConfig: {},
    status: 'OFFLINE', statusExpiresAt: null, mcpServerIds: [], skillPackageIds: [], variables: {}, configurationProblems: [], capabilities: [],
    version, createdAt: 1, updatedAt: 1,
  }
  const ctx = {
    baseUrl: 'https://studio-context.example.test:18443/some/path',
    writeArtifact(name, content) { secrets.push({ name, content: String(content) }) },
    async call(method, path, body) {
      calls.push({ method, path, body })
      const environmentPath = `/api/platform/environments/${ENVIRONMENT_ID}`
      if (method === 'GET' && path === '/api/auth/deployment') return { json: { deploymentId: DEPLOYMENT_ID } }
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
      if (method === 'GET' && path === environmentPath) return { json: { ...card, version } }
      if (method === 'DELETE' && path.startsWith(`${environmentPath}?`)) {
        assert.equal(new URL(path, 'http://matrix.local').searchParams.get('expectedVersion'), version)
        deleted = true
        return { json: null }
      }
      assert.fail(`unexpected call ${method} ${path}`)
    },
    async callAnonymous(method, path, body) {
      anonymousCalls.push({ method, path, body })
      if (method === 'GET') {
        const url = new URL(path, ctx.baseUrl)
        const base = `/api/platform/environments/${ENVIRONMENT_ID}`
        assert.ok([`${base}/install-script`, `${base}/uninstall-script`].includes(url.pathname))
        assert.equal(body, undefined)
        const os = url.searchParams.get('os')
        assert.deepEqual([...url.searchParams.keys()], os == null ? [] : ['os'])
        if (!['linux', 'windows', 'macos'].includes(os)) throw problemError(400, 'validation', 'invalid os', path)
        const action = url.pathname.endsWith('/install-script') ? 'install' : 'uninstall'
        return { json: wrapperFixture(os, action, url.origin), headers: scriptHeaders() }
      }
      assert.equal(method, 'POST')
      assert.equal(path, '/api/daemon/bind')
      assert.deepEqual(Object.keys(body).sort(), ['bindCode', 'environmentId'])
      if (body.environmentId === ENVIRONMENT_ID && body.bindCode === pendingCode) {
        pendingCode = null
        version = String(BigInt(version) + 1n)
        return {
          status: 200,
          json: {
            deploymentId: DEPLOYMENT_ID,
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
  assert.deepEqual(anonymousCalls.filter(({ method }) => method === 'POST').map(({ body }) => body), [
    { environmentId: ENVIRONMENT_ID, bindCode: 'synthetic-bind-code-1' },
    { environmentId: SELECTOR, bindCode: 'synthetic-bind-code-2' },
    { environmentId: ENVIRONMENT_ID, bindCode: 'synthetic-bind-code-2' },
    { environmentId: ENVIRONMENT_ID, bindCode: 'synthetic-bind-code-2' },
  ], 'case must reject both the replaced code and a compound wire ID, redeem the replacement, then reject replay')
  assert.equal(version, '1')
  assert.equal(deleted, true)
  assert.deepEqual(secrets, [], 'case must not write code, script or credential artifacts')
  assert.equal(calls.filter((call) => call.path.endsWith('/bind-codes')).length, 2)
  for (const action of ['install', 'uninstall']) {
    const scriptCalls = anonymousCalls.filter(({ path }) => path.includes(`/${action}-script`))
    assert.deepEqual(scriptCalls.map(({ path }) => new URL(path, ctx.baseUrl).searchParams.get('os')),
      action === 'install' ? [null, 'solaris', 'linux', 'macos', 'windows'] : ['linux', 'macos', 'windows', null, 'solaris'])
  }
  assert.equal(calls.some(({ path }) => path.includes('-script') || path === '/api/daemon/bind'), false,
    'install, uninstall and bind must use the explicit anonymous transport')
})

test('uninstall script assertion checks card identity and excludes secrets', () => {
  // Test intent: detect card mismatch and leakage from scripts generated for each OS.
  const options = {
    selector: SELECTOR,
    secrets: ['synthetic-bind-code', 'card note', 'https://studio.example.com'],
    operatingSystem: 'linux',
  }
  const script = wrapperFixture('linux', 'uninstall')
  assert.doesNotThrow(() => assertUninstallScript(script, options))
  assert.throws(() => assertUninstallScript(script.replace(SELECTOR, ENVIRONMENT_ID), options), /deployment-scoped card selector/)
  assert.throws(() => assertUninstallScript(`${script}synthetic-bind-code`, options), /secrets/)
  assert.throws(() => assertUninstallScript(`${script} --delete-card-data`, options), /preserve card data/)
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
