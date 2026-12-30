import assert from 'node:assert/strict'
import test from 'node:test'

import { ALL_CASES, getCase } from '../run-matrix.mjs'
import { cases as syncCases } from '../cases/config-sync.mjs'
import { cases as environmentCardCases } from '../cases/environment-install-config.mjs'
import { HttpError } from '../lib/http.mjs'

const CASE_IDS = [
  'config_sync.inventory_contract',
  'config_sync.provider_roundtrip_same_name',
  'config_sync.import_precheck_and_partial_confirmation',
  'config_sync.environment_missing_skill_package',
  'config_sync.environment_identity_and_token',
  'config_sync.config_hard_invalid_precheck',
  'config_sync.system_settings_separate_admin_contract',
]

test('Config Sync L1 inventory matches the current user and administrator contracts', () => {
  // Config Sync cases must remain free, registered L1 cases with current paths and contract descriptions.
  const syncCaseIds = syncCases.map((entry) => entry.id)
  assert.deepEqual(syncCaseIds, CASE_IDS)
  for (const id of CASE_IDS) {
    const entry = getCase(id)
    assert.ok(entry, `case ${id} should be found via getCase`)
    assert.ok(ALL_CASES.includes(entry), `case ${id} should be in ALL_CASES`)
    assert.equal(entry.level, 'L1', `case ${id} must remain L1`)
    assert.deepEqual(Array.from(entry.requires), [], `case ${id} must not require paid models or optional tools`)
    assert.match(entry.docs, /\/api\/(me\/config-sync|platform\/config-sync\/system-settings)/,
      `case ${id} documentation must describe the current API`)
  }
  const lastEnvironmentCard = ALL_CASES.indexOf(environmentCardCases.at(-1))
  assert.ok(lastEnvironmentCard >= 0 && lastEnvironmentCard < ALL_CASES.indexOf(syncCases[0]),
    'the final environment card case must precede Config Sync')
  assert.ok(ALL_CASES.every((entry) => entry.requires instanceof Set))
  assert.equal(new Set(ALL_CASES.map((entry) => entry.id)).size, ALL_CASES.length)
  assert.throws(() => getCase('unknown.case'), /unknown case: unknown.case/)
})

test('Config Sync test inventory covers non-overwrite and no-secret guarantees', () => {
  const provider = getCase('config_sync.provider_roundtrip_same_name').docs
  assert.match(provider, /不含凭据/)
  assert.match(provider, /keepExisting/)
  assert.match(provider, /不推进版本/)

  const partial = getCase('config_sync.import_precheck_and_partial_confirmation').docs
  assert.match(partial, /credentialsRequired/)
  assert.match(partial, /allowPartial=true/)

  const missingSkill = getCase('config_sync.environment_missing_skill_package').docs
  assert.match(missingSkill, /按技能包名称记录/)
  assert.match(missingSkill, /allowPartial=true/)

  const environment = getCase('config_sync.environment_identity_and_token').docs
  assert.match(environment, /只携带 name、note、mcpServerNames、skillPackageNames 和 daemonConfig/)
  assert.match(environment, /不含数字 ID 或 MCP 凭据/)
  assert.match(environment, /LSP 不属于 Environment 卡片配置/)

  const system = getCase('config_sync.system_settings_separate_admin_contract').docs
  assert.match(system, /kk-studio-system-settings-v1/)
  assert.match(system, /allowedPrivateDestinations/)
})

/** Runs the missing-skill case for an owner with an empty skill library. */
async function runMissingSkillCase({ dropAgent = false, reportSkipped = true } = {}) {
  const agentId = '9007199254740993'
  const environmentId = '9007199254740994'
  let agent = null
  let environment = null
  const deletes = []
  const owner = {
    async call(method, path, body) {
      if (method === 'DELETE') {
        deletes.push(path)
        if (path.includes('/agents/')) agent = null
        else environment = null
        return { status: 204, json: null }
      }
      if (path === '/api/platform/agents') return { json: agent ? [agent] : [] }
      if (path === '/api/platform/environments') return { json: environment ? [environment] : [] }
      if (path === `/api/platform/environments/${environmentId}`) return { json: environment }
      if (path.endsWith('/export')) {
        assert.deepEqual(body.items, [{ kind: 'agents', name: `${environment.name}/${agent.name}` }])
        return {
          json: { yaml: `format: kk-studio-user-config-v1\nagents:\n- name: ${agent.name}\n  cliPermissions:\n  - COLLABORATE\n` },
        }
      }
      const { agents: [entry], environments: [card, ...invalid] } = JSON.parse(body.yaml)
      assert.ok(!('skills' in entry) && invalid.every(env => env.skillPackageNames.length === 1))
      const key = `${entry.environmentName}/${entry.name}`
      const refs = [{ kind: 'environments', name: card.name }, ...(dropAgent ? [] : [{ kind: 'agents', name: key }])]
      const skipped = reportSkipped
        ? invalid.map(({ name }) => ({ kind: 'environments', name, reason: 'missing MCP server or skill package' }))
        : []
      if (path.endsWith('/check-import')) {
        return { json: { created: refs, conflicts: [], skipped, credentialsRequired: [] } }
      }
      if (!body.allowPartial) throw new HttpError(400, JSON.stringify({ code: 'validation' }), path)
      agent = { id: agentId, name: entry.name, cliPermissions: entry.cliPermissions, version: '0' }
      environment = { id: environmentId, name: card.name, version: '0' }
      return { json: { imported: refs, skipped, credentialsRequired: [] } }
    },
  }
  await getCase('config_sync.environment_missing_skill_package').run({ createUser: async () => owner })
  return deletes
}

test('missing skill case requires the kept Agent and every skipped environment in the report', async () => {
  assert.deepEqual(await runMissingSkillCase(), [
    '/api/platform/agents/9007199254740993?expectedVersion=0',
    '/api/platform/environments/9007199254740994?expectedVersion=0',
  ])
  await assert.rejects(runMissingSkillCase({ dropAgent: true }), /must still be importable/)
  await assert.rejects(runMissingSkillCase({ reportSkipped: false }), /deep-equal/)
})

test('Environment sync imports portable MCP and rejects an export that contains a credential', async () => {
  const sourceId = '9007199254740993'
  const targetId = '9007199254740994'
  const run = async ({ leak }) => {
    let card
    let yaml
    let ref
    const deleted = []
    const serverRef = { kind: 'mcpServers', name: 'fixture' }
    let server
    const actor = (id, serverId) => ({
      async call(method, path, body) {
        if (method === 'POST' && path === '/api/platform/mcp-servers') {
          assert.equal(id, sourceId)
          assert.equal(body.name, serverRef.name)
          const entries = Object.entries(body.secretPatch.env)
          assert.equal(entries.length, 1)
          const [[key, { operation, value }]] = entries
          assert.equal(operation, 'SET')
          server = { id: serverId, version: '0', name: body.name, config: body.config, secretConfigured: { [`env.${key}`]: true } }
          yaml = `format: kk-studio-user-config-v1\nmcpServers:\n- name: fixture\n  config:\n    type: stdio\n    command: mcp-test\n    enabled: false\n`
          if (leak) yaml += `    env:\n      ${key}: ${value}\n`
          return { json: server }
        }
        if (path === `/api/platform/mcp-servers/${serverId}?expectedVersion=0`) {
          assert.equal(method, 'DELETE')
          deleted.push(serverId)
          return { status: 204 }
        }
        if (method === 'POST' && path === '/api/platform/environments') {
          assert.equal(id, sourceId)
          assert.deepEqual(body.daemonConfig, {})
          assert.deepEqual(body.mcpServerIds, [serverId])
          assert.deepEqual(body.skillPackageIds, [])
          card = { ...body, id, version: '0', daemonConfig: { builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], localAgent: { maxConcurrentSessions: 4 } } }
          ref = { kind: 'environments', name: card.name }
          yaml += `environments:\n- name: ${card.name}\n  note: ${card.note}\n  mcpServerNames:\n  - fixture\n  skillPackageNames: []\n  daemonConfig:\n    builtinAgentsMdPaths:\n    - ~/.agents/AGENTS.md\n    localAgent:\n      maxConcurrentSessions: 4\n`
          return { json: card }
        }
        if (path.endsWith('/export')) {
          assert.equal(id, sourceId)
          assert.deepEqual(body, { items: [ref] })
          return { json: { yaml } }
        }
        if (path.endsWith('/check-import') || path.endsWith('/import')) {
          assert.equal(id, targetId)
          const check = path.endsWith('/check-import')
          assert.deepEqual(body, check ? { yaml } : { yaml, allowPartial: false })
          return { json: { ...(check ? { created: [serverRef, ref], conflicts: [] } : { imported: [serverRef, ref] }),
            skipped: [], credentialsRequired: [serverRef] } }
        }
        if (path === '/api/platform/mcp-servers') {
          assert.equal(id, targetId)
          return { json: [{ ...server, id: serverId, secretConfigured: {} }] }
        }
        if (path === '/api/platform/environments') {
          assert.equal(id, targetId)
          const imported = structuredClone(card)
          imported.id = id
          imported.mcpServerIds = [serverId]
          return { json: [imported] }
        }
        if (method === 'GET') {
          assert.equal(path, `/api/platform/environments/${id}`)
          return { json: { version: '0' } }
        }
        assert.equal(method, 'DELETE')
        assert.equal(path, `/api/platform/environments/${id}?expectedVersion=0`)
        deleted.push(id)
        return { status: 204, json: null }
      },
    })
    const users = [actor(sourceId, '9007199254740995'), actor(targetId, '9007199254740996')]
    const scenario = getCase('config_sync.environment_identity_and_token').run({ createUser: async () => users.shift() })
    if (leak) await assert.rejects(scenario, /MCP credentials must not be exported/)
    else await scenario
    assert.deepEqual(deleted, leak ? [sourceId, '9007199254740995'] : [targetId, sourceId, '9007199254740996', '9007199254740995'])
  }
  await run({ leak: false })
  await run({ leak: true })
})

test('hard invalid Config Sync probes unknown fields, retired LSP card config and raw MCP secrets', async () => {
  // Generic unknown names prove the current rule instead of pinning retired field/category names.
  const documents = []
  const owner = {
    async call(method, path, body) {
      if (method === 'GET') return { status: 200, json: [] }
      assert.deepEqual(Object.keys(body).sort(), path.endsWith('/check-import') ? ['yaml'] : ['allowPartial', 'yaml'])
      documents.push(JSON.parse(body.yaml))
      throw new HttpError(400, JSON.stringify({ code: 'validation' }), path)
    },
  }
  await getCase('config_sync.config_hard_invalid_precheck').run({
    createUser: async () => owner,
  })
  const rootKeys = new Set(documents.flatMap((doc) => Object.keys(doc)))
  assert.ok(rootKeys.has('unknownCategory'), JSON.stringify([...rootKeys]))
  assert.ok(!rootKeys.has('settings'), JSON.stringify([...rootKeys]))
  const environmentKeys = new Set(documents.flatMap((doc) => (
    Array.isArray(doc.environments) ? doc.environments.flatMap((entry) => Object.keys(entry)) : []
  )))
  assert.ok(environmentKeys.has('unknownField'), JSON.stringify([...environmentKeys]))
  assert.ok(!environmentKeys.has('installConfig') && !environmentKeys.has('operatingSystem'), JSON.stringify([...environmentKeys]))
  const configs = documents.flatMap((doc) => doc.environments?.[0]?.daemonConfig ?? [])
  assert.equal(configs.filter((config) => Object.hasOwn(config, 'lsp')).length, 2)
  for (const field of ['env', 'headers']) {
    assert.equal(documents.filter(doc => Object.hasOwn(doc.mcpServers?.[0].config ?? {}, field)).length, 2)
  }
})
