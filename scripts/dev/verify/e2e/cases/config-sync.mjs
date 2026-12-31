import assert from 'node:assert/strict'
import { assertDecimalVersion, assertExactFields, cid, expectHttpError } from '../lib/http.mjs'
import {
  environmentCreateBody,
  deleteMcpServerFixture,
  providerCreateBody,
  deleteAgentFixture,
  deleteEnvironmentFixture,
} from '../lib/fixtures.mjs'
import { createCaseAdder } from '../lib/registry.mjs'
import { assertEntityId } from '../ui/wire-ids.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)

const USER_SYNC = '/api/me/config-sync'
const USER_FORMAT = 'kk-studio-user-config-v1'
const SYSTEM_SYNC = '/api/platform/config-sync/system-settings'
const SYSTEM_FORMAT = 'kk-studio-system-settings-v1'

function ref(kind, name) {
  return { kind, name }
}

function assertRefs(items, label) {
  assert(Array.isArray(items), `${label} must be an array`)
  for (const item of items) {
    assertExactFields(item, ['kind', 'name'], label)
  }
}

function assertImportCheck(data) {
  assertExactFields(data, ['created', 'conflicts', 'skipped', 'credentialsRequired'], 'import check')
  for (const key of ['created', 'conflicts', 'credentialsRequired']) {
    assertRefs(data[key], `import check ${key}`)
  }
  assert(Array.isArray(data.skipped), 'import check skipped must be an array')
  for (const item of data.skipped) {
    assertExactFields(item, ['kind', 'name', 'reason'], 'skipped item')
  }
}

async function providerList(user) {
  const { json } = await user.call('GET', '/api/platform/providers')
  return json
}

async function deleteProvider(user, name) {
  const found = (await providerList(user)).find((provider) => provider.name === name)
  if (found) {
    await user.call(
      'DELETE',
      `/api/platform/providers/${encodeURIComponent(name)}?expectedVersion=${encodeURIComponent(String(found.version))}`,
    )
  }
}

async function deleteEnvironment(user, id) {
  if (!id) {
    return
  }
  await deleteEnvironmentFixture(user, id)
}

registerCase({
  id: 'config_sync.inventory_contract',
  level: 'L1',
  title: 'Config Sync 当前用户 inventory 契约与资产隔离',
  docs: '两个普通用户分别读取 GET /api/me/config-sync；inventory 只含本人可导出的引用及依赖，不返回配置值、凭据或连接字段',
  async run(ctx) {
    const owner = await ctx.createUser()
    const other = await ctx.createUser()
    const providerBody = providerCreateBody(cid().slice(0, 8))
    let providerName = null
    try {
      const { json: created } = await owner.call('POST', '/api/platform/providers', providerBody)
      providerName = created.name
      assert(providerName, 'created provider must have a name')

      const { json: ownerInventory } = await owner.call('GET', USER_SYNC)
      const { json: otherInventory } = await other.call('GET', USER_SYNC)
      for (const inventory of [ownerInventory, otherInventory]) {
        assert(Array.isArray(inventory.items), 'inventory items must be an array')
        for (const item of inventory.items) {
          assertExactFields(item, ['dependencies', 'kind', 'name'], 'inventory item')
          assert(Array.isArray(item.dependencies), 'dependencies must be an array')
          for (const dependency of item.dependencies) {
            assertExactFields(dependency, ['kind', 'name'], 'dependency ref')
          }
        }
      }
      assert(ownerInventory.items.some((item) => item.kind === 'providers' && item.name === providerName),
        'owner inventory must include the owner provider')
      assert(!otherInventory.items.some((item) => item.name === providerName),
        'another user inventory must not expose the owner provider')
    } finally {
      if (providerName) {
        await deleteProvider(owner, providerName)
      }
    }
  },
})

registerCase({
  id: 'config_sync.provider_roundtrip_same_name',
  level: 'L1',
  title: 'Config Sync Provider 可移植导出与冲突保留',
  docs: 'POST /api/me/config-sync/{export,check-import,import}：Provider YAML 使用个人格式且不含凭据；同名项列为 conflict，未确认时拒绝，精确确认 keepExisting 后保留原配置且不推进版本',
  async run(ctx) {
    const owner = await ctx.createUser()
    const createBody = providerCreateBody(cid().slice(0, 8))
    const { json: created } = await owner.call('POST', '/api/platform/providers', createBody)
    const providerName = created.name
    const initialVersion = String(created.version)

    try {
      const { json: exportData, headers } = await owner.call('POST', `${USER_SYNC}/export`, {
        items: [ref('providers', providerName)],
      })
      const yaml = exportData?.yaml
      assert(typeof yaml === 'string' && yaml.includes(`format: ${USER_FORMAT}`), 'export must use the personal format marker')
      assert(yaml.includes(providerName), 'export must contain the selected provider')
      assert(!yaml.includes('sk-e2e-test') && !/credential\s*:/.test(yaml), 'provider credential must not enter YAML')
      assert(yaml.includes('https://example.com/v1'), 'fixture must use a public example destination')
      assert(headers.get('cache-control') === 'no-store', 'export response must be no-store')

      const { json: checkData } = await owner.call('POST', `${USER_SYNC}/check-import`, { yaml })
      assertImportCheck(checkData)
      assert.deepEqual(checkData.created, [])
      assert.deepEqual(checkData.conflicts, [ref('providers', providerName)])
      const precheckProvider = (await providerList(owner)).find((provider) => provider.name === providerName)
      assert.equal(String(precheckProvider.version), initialVersion, 'precheck must not write')

      await expectHttpError(
        () => owner.call('POST', `${USER_SYNC}/import`, { yaml, allowPartial: false }),
        { status: 409, code: 'conflict', reason: 'CONFIG_SYNC_CONFLICTS' },
      )
      await expectHttpError(
        () => owner.call('POST', `${USER_SYNC}/import`, {
          yaml,
          keepExisting: true,
          confirmedConflicts: [],
          allowPartial: false,
        }),
        { status: 409, code: 'conflict', reason: 'CONFIG_SYNC_CONFLICTS' },
      )
      const { json: result } = await owner.call('POST', `${USER_SYNC}/import`, {
        yaml,
        keepExisting: true,
        confirmedConflicts: checkData.conflicts,
        allowPartial: false,
      })
      assert(Array.isArray(result.imported) && result.imported.length === 0, 'kept conflict must not be imported')
      assert(result.skipped.some((item) => item.kind === 'providers' && item.name === providerName),
        'kept conflict must be reported as skipped')
      const unchanged = (await providerList(owner)).find((provider) => provider.name === providerName)
      assert.equal(String(unchanged.version), initialVersion, 'keepExisting must not advance the existing provider version')
      assert.equal(unchanged.description, createBody.description, 'keepExisting must preserve existing values')
    } finally {
      await deleteProvider(owner, providerName)
    }
  },
})

registerCase({
  id: 'config_sync.import_precheck_and_partial_confirmation',
  level: 'L1',
  title: 'Config Sync 部分导入授权与待配置凭据',
  docs: 'POST /api/me/config-sync/check-import 与 /import：check-import 只读返回 created/skipped/credentialsRequired；存在 skip 时未授权的 import 不写入，allowPartial=true 只导入可用 Provider 且不导入凭据',
  async run(ctx) {
    const owner = await ctx.createUser()
    const suffix = cid().slice(0, 8)
    const validName = `e2e-sync-valid-${suffix}`
    const skippedName = `e2e-sync-skip-${suffix}`
    const yaml = JSON.stringify({
      format: USER_FORMAT,
      providers: [
        {
          name: validName,
          description: 'portable E2E provider',
          providerType: 'openai',
          baseUrl: 'https://example.com/v1',
          modelCallTimeoutMillis: 1800000,
          modelCallIdleTimeoutMillis: 120000,
        },
        {
          name: skippedName,
          description: 'unknown entry field must skip this item',
          providerType: 'openai',
          baseUrl: 'https://example.com/v1',
          modelCallTimeoutMillis: 1800000,
          modelCallIdleTimeoutMillis: 120000,
          futureField: true,
        },
      ],
    })

    try {
      const { json: check, headers } = await owner.call('POST', `${USER_SYNC}/check-import`, { yaml })
      assertImportCheck(check)
      assert(headers.get('cache-control') === 'no-store', 'precheck response must be no-store')
      assert.deepEqual(check.created, [ref('providers', validName)])
      assert(check.skipped.some((item) => item.kind === 'providers' && item.name === skippedName),
        'unknown entry field must be reported as a skipped item')
      assert(check.credentialsRequired.some((item) => item.kind === 'providers' && item.name === validName),
        'provider without a secret must be listed as needing credentials')
      assert(!(await providerList(owner)).some((provider) => provider.name === validName), 'precheck must not write')

      await expectHttpError(
        () => owner.call('POST', `${USER_SYNC}/import`, { yaml, allowPartial: false }),
        { status: 400, code: 'validation' },
      )
      assert(!(await providerList(owner)).some((provider) => provider.name === validName),
        'partial import without explicit authorization must not write')

      const { json: result } = await owner.call('POST', `${USER_SYNC}/import`, { yaml, allowPartial: true })
      assert.deepEqual(result.imported, [ref('providers', validName)])
      assert(result.skipped.some((item) => item.kind === 'providers' && item.name === skippedName),
        'import result must retain the skip reason')
      assert(result.credentialsRequired.some((item) => item.kind === 'providers' && item.name === validName),
        'import result must identify the provider that still needs credentials')
      assert((await providerList(owner)).some((provider) => provider.name === validName), 'authorized provider must exist')
      assert(!(await providerList(owner)).some((provider) => provider.name === skippedName), 'skipped provider must not exist')
    } finally {
      await deleteProvider(owner, validName)
    }
  },
})

registerCase({
  id: 'config_sync.environment_missing_skill_package',
  level: 'L1',
  title: 'Config Sync 缺少技能包时跳过关联环境',
  docs: 'POST /api/me/config-sync/check-import 与 /import：环境按技能包名称记录引用，缺包环境逐个列入 skipped，未授权不写入，allowPartial=true 导入独立环境和 Agent 并保留 CLI 权限',
  async run(ctx) {
    const owner = await ctx.createUser()
    const suffix = cid().slice(0, 8)
    const envName = `e2e-sync-skill-env-${suffix}`
    const agentName = `e2e-sync-skill-agent-${suffix}`
    const key = `${envName}/${agentName}`
    const missingNames = [`missing-review-${suffix}`, `missing-helper-${suffix}`]
    const skipped = missingNames.map(name => ({ kind: 'environments', name, reason: 'missing MCP server or skill package' }))
    const yaml = JSON.stringify({
      format: USER_FORMAT,
      agents: [{
        name: agentName,
        description: 'portable E2E Agent',
        driver: 'local',
        environmentName: envName,
        runtime: 'claude',
        launchArgs: [],
        cliPermissions: ['COLLABORATE'],
      }],
      environments: [
        { name: envName, note: 'portable E2E card', daemonConfig: {} },
        ...missingNames.map((name, index) => ({ name, daemonConfig: {}, skillPackageNames: [`missing-${index}`] })),
      ],
    })
    const agentList = async () => (await owner.call('GET', '/api/platform/agents')).json

    try {
      const { json: check } = await owner.call('POST', `${USER_SYNC}/check-import`, { yaml })
      assertImportCheck(check)
      assert(check.created.some((item) => item.kind === 'agents' && item.name === key),
        'an independent Agent must still be importable')
      assert.deepEqual(check.skipped, skipped)

      await expectHttpError(
        () => owner.call('POST', `${USER_SYNC}/import`, { yaml, allowPartial: false }),
        { status: 400, code: 'validation' },
      )
      assert(!(await agentList()).some((agent) => agent.name === agentName),
        'missing skill packages must block Agent import when allowPartial is false')

      const { json: result } = await owner.call('POST', `${USER_SYNC}/import`, { yaml, allowPartial: true })
      assert(result.imported.some((item) => item.kind === 'agents' && item.name === key),
        'the Agent must be imported with its own environment')
      assert.deepEqual(result.skipped, skipped)
      const imported = (await agentList()).find((agent) => agent.name === agentName)
      assert(imported, 'imported Agent must exist')
      assertEntityId(imported.id, 'imported Agent.id')
      assert.deepEqual(imported.cliPermissions, ['COLLABORATE'])
      const { json: environments } = await owner.call('GET', '/api/platform/environments')
      assert(!environments.some(item => missingNames.includes(item.name)), 'invalid environments must be skipped')
      const { json: exported } = await owner.call('POST', `${USER_SYNC}/export`, { items: [ref('agents', key)] })
      assert(/^\s*cliPermissions:\s*-\s*COLLABORATE\s*$/m.test(exported.yaml), 'export must keep CLI permissions')
      assert(!/^(?:\s*)(?:skills|skillIds|useProjectSkills):/m.test(exported.yaml), 'no Agent skill selection')
    } finally {
      await deleteAgentFixture(owner, agentName)
      const { json: environments } = await owner.call('GET', '/api/platform/environments')
      await deleteEnvironment(owner, environments.find((environment) => environment.name === envName)?.id)
    }
  },
})

registerCase({
  id: 'config_sync.environment_identity_and_token',
  level: 'L1',
  title: 'Config Sync Environment 可移植配置与身份隔离',
  docs: 'POST /api/me/config-sync/{export,check-import,import}：Environment YAML 只携带 name、note、mcpServerNames、skillPackageNames 和 daemonConfig，不含数字 ID 或 MCP 凭据；普通 MCP 配置可移植，导入到另一用户分配新 ID 并提示配置凭据；LSP 不属于 Environment 卡片配置',
  async run(ctx) {
    const source = await ctx.createUser()
    const target = await ctx.createUser()
    const envName = `e2e-sync-env-${cid().slice(0, 8)}`
    let sourceId = null
    let targetId = null
    const secretName = 'E2E_SYNC_MCP_VALUE'
    const secret = `e2e-mcp-fixture-${cid()}`
    const server = { type: 'stdio', command: 'mcp-test', enabled: false }
    const serverRef = ref('mcpServers', 'fixture')
    const items = [serverRef, ref('environments', envName)]
    const { json: asset } = await source.call('POST', '/api/platform/mcp-servers', {
      name: serverRef.name, config: server,
      secretPatch: { env: { [secretName]: { operation: 'SET', value: secret } } },
    })
    let targetAsset
    try {
      assertEntityId(asset.id, 'source MCP.id')
      const { json: created } = await source.call('POST', '/api/platform/environments',
        environmentCreateBody(envName, { daemonConfig: {}, mcpServerIds: [asset.id] }))
      sourceId = created.id
      assertEntityId(sourceId, 'source Environment.id')
      assert.deepEqual(created.mcpServerIds, [asset.id])
      assert.deepEqual(created.daemonConfig, {
        builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], localAgent: { maxConcurrentSessions: 4 },
      })
      const { secretConfigured, config: portableServer } = asset
      assert.equal(secretConfigured?.[`env.${secretName}`], true)
      assert(!Object.hasOwn(portableServer, 'env') && !Object.hasOwn(portableServer, 'headers'),
        'Environment readback must not expose MCP secret maps')
      assert.equal(portableServer.type, server.type)
      assert.equal(portableServer.command, server.command)
      assert.equal(portableServer.enabled, false)
      const { json: exported } = await source.call('POST', `${USER_SYNC}/export`, {
        items: [ref('environments', envName)],
      })
      const yaml = exported?.yaml
      assert(typeof yaml === 'string' && yaml.includes(`format: ${USER_FORMAT}`), 'export must use the personal format marker')
      assert(yaml.includes(envName), 'export must contain the selected card')
      const cards = yaml.slice(yaml.indexOf('\nenvironments:\n'))
      assert.deepEqual([...cards.matchAll(/^(?:- | {2})([A-Za-z]+):/gm)].map(match => match[1]), ['name', 'note', 'mcpServerNames', 'skillPackageNames', 'daemonConfig'],
        'an exported card must carry only its portable fields')
      assert(!yaml.includes(sourceId) && !yaml.includes(asset.id), 'Environment and MCP IDs must not be exported')
      assert(!yaml.includes(secret) && !yaml.includes(secretName)
        && !/^\s*(?:env|headers|secretConfigured):/m.test(yaml), 'MCP credentials must not be exported')
      assert(yaml.includes('mcp-test') && !/^\s*lsp:/m.test(yaml), 'only portable MCP configuration belongs in the export')

      const { json: check } = await target.call('POST', `${USER_SYNC}/check-import`, { yaml })
      assertImportCheck(check)
      assert.deepEqual(check.created, items)
      assert.deepEqual(check.conflicts, [])
      assert.deepEqual(check.credentialsRequired, [serverRef])
      const { json: result } = await target.call('POST', `${USER_SYNC}/import`, { yaml, allowPartial: false })
      assert.deepEqual(result.imported, items)
      assert.deepEqual(result.credentialsRequired, [serverRef])
      const { json: servers } = await target.call('GET', '/api/platform/mcp-servers')
      targetAsset = servers.find(item => item.name === serverRef.name)
      const { json: targetEnvironments } = await target.call('GET', '/api/platform/environments')
      const imported = targetEnvironments.find((environment) => environment.name === envName)
      assert(imported, 'target user must own the imported environment')
      targetId = imported.id
      assertEntityId(targetId, 'imported Environment.id')
      assert.notEqual(targetId, sourceId, 'import must create identity in the target user namespace')
      assert.equal(imported.note, created.note)
      assertEntityId(targetAsset?.id, 'imported MCP.id')
      assert.notEqual(targetAsset.id, asset.id)
      assert.deepEqual(targetAsset.config, portableServer)
      assert.deepEqual(targetAsset.secretConfigured, {})
      assert.deepEqual(imported.mcpServerIds, [targetAsset.id])
      assert.deepEqual(imported.skillPackageIds, [])
      assert.deepEqual(imported.daemonConfig, created.daemonConfig)
    } finally {
      await deleteEnvironment(target, targetId)
      await deleteEnvironment(source, sourceId)
      if (targetAsset) await deleteMcpServerFixture(target, targetAsset)
      await deleteMcpServerFixture(source, asset)
    }
  },
})

registerCase({
  id: 'config_sync.config_hard_invalid_precheck',
  level: 'L1',
  title: 'Config Sync 个人格式拒绝不支持的类别',
  docs: 'POST /api/me/config-sync/check-import 与 /import：个人格式只接受 providers/models/agents/mcpServers/skillPackages/environments/plugins；未知顶层类别、Environment 未知字段、非法 daemonConfig、卡片 LSP 配置及 MCP 明文凭据均硬拒绝，不产生配置写入',
  async run(ctx) {
    const owner = await ctx.createUser()
    const suffix = cid().slice(0, 8)
    const invalidEntries = [
      { unknownField: true },
      {},
      { daemonConfig: null },
      { daemonConfig: { proxyUrl: 'https://127.0.0.1:7890' } },
      { daemonConfig: { unsupported: true } },
      { daemonConfig: { lsp: { servers: {} } } },
      { daemonConfig: { mcpServers: {} } },
    ]
    const invalidServers = [
      { type: 'stdio', command: 'mcp-test', env: { TOKEN: 'fixture' } },
      { type: 'http', url: 'https://example.com/mcp', headers: { Authorization: 'fixture' } },
    ]
    const before = (await owner.call('GET', '/api/platform/environments')).json
    assert(Array.isArray(before), 'environment list must be readable')
    const names = invalidEntries.map((_, index) => `e2e-sync-invalid-${suffix}-${index}`)

    const unsupportedCategories = JSON.stringify({ format: USER_FORMAT, unknownCategory: {} })
    for (const path of [`${USER_SYNC}/check-import`, `${USER_SYNC}/import`]) {
      const checkOnly = path.endsWith('/check-import')
      const request = (yaml) => checkOnly ? { yaml } : { yaml, allowPartial: true }
      await expectHttpError(
        () => owner.call('POST', path, request(unsupportedCategories)),
        { status: 400, code: 'validation' },
      )
      for (const config of invalidServers) {
        const yaml = JSON.stringify({ format: USER_FORMAT, mcpServers: [{ name: `invalid-${suffix}`, config }] })
        await expectHttpError(() => owner.call('POST', path, request(yaml)), { status: 400, code: 'validation' })
      }
      for (let index = 0; index < invalidEntries.length; index += 1) {
        const yaml = JSON.stringify({
          format: USER_FORMAT,
          environments: [{ name: names[index], note: 'invalid shape probe', ...invalidEntries[index] }],
        })
        await expectHttpError(
          () => owner.call('POST', path, request(yaml)),
          { status: 400, code: 'validation' },
        )
      }
    }

    const servers = (await owner.call('GET', '/api/platform/mcp-servers')).json
    assert(!servers.some(server => server.name === `invalid-${suffix}`), 'invalid MCP secrets must not create any server')
    const after = (await owner.call('GET', '/api/platform/environments')).json
    assert(!after.some((environment) => names.includes(environment.name)),
      'invalid Environment shapes must not create any card')
  },
})

registerCase({
  id: 'config_sync.system_settings_separate_admin_contract',
  level: 'L1',
  title: 'Config Sync 管理员系统设置独立格式与 allowlist 保留',
  docs: 'POST /api/platform/config-sync/system-settings/{export,import}：管理员使用独立 system-settings export/import；YAML 使用 kk-studio-system-settings-v1、不携带 allowedPrivateDestinations，导入保留目标实例现值',
  async run(ctx) {
    const { json: before } = await ctx.call('GET', '/api/platform/settings')
    const { json: exported, headers } = await ctx.call('POST', `${SYSTEM_SYNC}/export`)
    const yaml = exported?.yaml
    assert(typeof yaml === 'string' && yaml.includes(`format: ${SYSTEM_FORMAT}`), 'system export must use the system settings format')
    assert(!/^\s*backendNetwork:/m.test(yaml) && !yaml.includes('allowedPrivateDestinations'),
      'backend network settings must be omitted from system YAML')
    assert(!yaml.includes('mux_static_key'), 'server private key must not be exported')
    assert(headers.get('cache-control') === 'no-store', 'system export must be no-store')

    const ordinaryUser = await ctx.createUser()
    for (const [operation, body] of [['export', undefined], ['import', { yaml }]]) {
      await expectHttpError(() => ordinaryUser.call('POST', `${SYSTEM_SYNC}/${operation}`, body), {
        status: 403, code: 'forbidden', reason: 'ADMIN_REQUIRED',
      })
    }

    const { json: imported } = await ctx.call('POST', `${SYSTEM_SYNC}/import`, { yaml })
    assertExactFields(imported, ['version'], 'system import result')
    assertDecimalVersion(imported.version, 'system import version')
    const { json: after } = await ctx.call('GET', '/api/platform/settings')
    assert.equal(after.version, imported.version, 'import result must match the persisted version')
    assert.deepEqual(after.backendNetwork, before.backendNetwork,
      'system import must preserve the target instance network settings')
  },
})
