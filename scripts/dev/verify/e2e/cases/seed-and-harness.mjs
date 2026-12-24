import { readFileSync } from 'node:fs'
import path from 'node:path'
import { isDeepStrictEqual } from 'node:util'

import {
  assert,
  assertExactFields,
  expectHttpError,
  httpJson,
  listResults,
  cid,
} from '../lib/http.mjs'
import {
  canonicalUuid,
  createChatSpaceSession,
  deleteChatSpaceSession,
  getThreadSnapshot,
  waitForQuiescentThread,
  listEnvironments,
} from '../lib/harness.mjs'
import { canonicalSeedCatalog, seedCatalogWithVariants } from '../lib/fixtures.mjs'
import { createCaseAdder } from '../lib/registry.mjs'
import { REPO_ROOT } from '../../../lib/repo-root.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)

const PI_MODEL_CATALOG = JSON.parse(
  readFileSync(
    path.join(
      REPO_ROOT,
      'server/platform/runtime/src/test/resources/fun/fengwk/kkstudio/platform/harness/persistence/postgresql/pi-model-catalog.json',
    ),
    'utf8',
  ),
)
const E2E_MODEL_VARIANTS = JSON.parse(
  readFileSync(
    path.join(
      REPO_ROOT,
      'server/platform/runtime/src/test/resources/fun/fengwk/kkstudio/platform/harness/persistence/postgresql/e2e-model-variants.json',
    ),
    'utf8',
  ),
)

registerCase({
  id: 'seed.structured_model_config',
  level: 'L1',
  title: 'Model 公开契约与 Pi 默认目录一致',
  docs: 'GET /api/platform/models：按全局逻辑名完整匹配 Pi 0.82.1 快照与公开字段集合；种子持久化形态的 variant 省略 protocolOptionsJson，公开契约返回 canonical 字符串（null/空 ≡ "{}"）',
  async run(ctx) {
    const { json } = await ctx.call('GET', '/api/platform/models')
    const models = listResults(json)
    const actualCatalog = models
      .map((model) => ({
        provider: model.providerName,
        name: model.name,
        modelId: model.modelId,
        description: model.description,
        config: model.config,
      }))
      .sort(compareModel)
    const expectedCatalog = canonicalSeedCatalog(
      seedCatalogWithVariants(PI_MODEL_CATALOG, E2E_MODEL_VARIANTS),
    ).sort(compareModel)
    assert(
      actualCatalog.length === expectedCatalog.length,
      `expected ${expectedCatalog.length} Pi models, got ${actualCatalog.length}`,
    )
    const mismatch = actualCatalog.findIndex(
      (model, index) => !isDeepStrictEqual(model, expectedCatalog[index]),
    )
    assert(
      mismatch === -1,
      `Pi model catalog mismatch at index ${mismatch}: ${JSON.stringify({
        expected: expectedCatalog[mismatch],
        actual: actualCatalog[mismatch],
      })}`,
    )
    for (const model of models) {
      canonicalUuid(model.id, 'ModelDTO.id')
      if (model.type === 'MODEL') {
        assertExactFields(
          model,
          ['id', 'name', 'type', 'providerName', 'modelId', 'description', 'config', 'version', 'createdAt', 'updatedAt'],
          'ModelDTO(MODEL)',
        )
        assert(model.group === undefined, 'MODEL wire contract must omit group')
        assert(model.providerName && model.name, JSON.stringify(model))
        assert(model.config?.defaultVariant, JSON.stringify(model.config))
        assert(
          Array.isArray(model.config?.variants) && model.config.variants.length > 0,
          JSON.stringify(model.config),
        )
        assert(Number(model.config?.limit?.context || 0) > 0, JSON.stringify(model.config))
      } else if (model.type === 'GROUP') {
        assertExactFields(
          model,
          ['id', 'name', 'type', 'description', 'config', 'group', 'version', 'createdAt', 'updatedAt'],
          'ModelDTO(GROUP)',
        )
        assert(model.group && Array.isArray(model.group.members), 'GROUP wire contract must include group with members')
      } else {
        throw new Error(`unknown model kind: ${model.kind}`)
      }
    }
    ctx.vars.seedModel = models.find(
      (model) => model.providerName === 'minimax' && model.name === 'MiniMax-M2.7',
    )
    assert(ctx.vars.seedModel, 'missing minimax/MiniMax-M2.7 seed model')
  },
})

registerCase({
  id: 'seed.agent_and_provider',
  level: 'L1',
  title: 'Agent/Provider seed 可用',
  docs: 'seed Agent 返回扁平 Builtin 配置，以 defaultModelId UUID 关联种子 Model；Provider 返回 UUID、名称、八种协议映射及 nullable baseUrl',
  async run(ctx) {
    const { json: agentsJson } = await ctx.call('GET', '/api/platform/agents')
    const agents = listResults(agentsJson)
    assert(agents.length > 0, 'no agents')
    const agent = agents.find((candidate) => candidate.name === 'default-assistant')
    assert(agent, 'missing default-assistant seed Agent')
    assertExactFields(agent, [
      'id', 'name', 'description', 'systemPrompt', 'driver', 'defaultModelId', 'variant',
      'tools', 'skillIds', 'useProjectSkills', 'subagentIds', 'launchArgs', 'sharedSpaceCount',
      'version', 'createdAt', 'updatedAt',
    ], 'AgentDTO')
    canonicalUuid(agent.id, 'AgentDTO.id')
    canonicalUuid(agent.defaultModelId, 'AgentDTO.defaultModelId')
    assert(agent.driver === 'builtin' && agent.sharedSpaceCount === 0, JSON.stringify(agent))
    assert(agent.useProjectSkills === false, 'seed Agent must not use project skills')
    for (const field of ['tools', 'skillIds', 'subagentIds', 'launchArgs']) {
      assert(isDeepStrictEqual(agent[field], []), `seed Agent ${field} must be empty`)
    }
    const models = listResults((await ctx.call('GET', '/api/platform/models')).json)
    const model = models.find((candidate) => candidate.id === agent.defaultModelId)
    assert(model?.name === 'MiniMax-M2.7' && model.config?.variants.some((variant) => variant.id === agent.variant),
      'seed Agent must reference the seeded Model and a supported variant')
    ctx.vars.agent = agent

    const { json: providersJson } = await ctx.call('GET', '/api/platform/providers')
    const providers = listResults(providersJson)
    const expectedProviderTypes = new Map([
      ['minimax', 'openai_responses'],
      ['openai', 'openai_responses'],
      ['xai', 'openai_responses'],
      ['deepseek', 'openai'],
      ['google', 'google'],
      ['anthropic', 'anthropic'],
      ['zai', 'openai'],
      ['minimax-anthropic', 'anthropic'],
    ])
    for (const [name, providerType] of expectedProviderTypes) {
      const provider = providers.find((candidate) => candidate.name === name)
      assert(provider?.providerType === providerType, JSON.stringify({ name, providerType, provider }))
      canonicalUuid(provider.id, 'ProviderDTO.id')
      const hasBaseUrl = Object.hasOwn(provider, 'baseUrl')
      assert(
        !hasBaseUrl || (typeof provider.baseUrl === 'string' && provider.baseUrl.length > 0),
        `ProviderDTO.baseUrl must be omitted or a non-empty string: ${JSON.stringify(provider)}`,
      )
      assertExactFields(
        provider,
        [
          'id', 'name', 'description', 'providerType', ...(hasBaseUrl ? ['baseUrl'] : []), 'credential',
          'modelCallTimeoutMillis', 'modelCallIdleTimeoutMillis', 'modelHttpRetryStatusCodes',
          'promptCacheRetentions', 'version', 'createdAt', 'updatedAt',
        ],
        'ProviderDTO',
      )
    }
    ctx.vars.provider = providers.find((provider) => provider.name === 'minimax')
  },
})

registerCase({
  id: 'catalog.internal_tools_hidden',
  level: 'L1',
  title: '内部 HOST Tool 与插件工具不进入 Agent 可选目录',
  docs: 'GET /api/platform/tools 返回可选工具（含 task，不含内部 compact 或独立插件工具）；每条目录项精确为 name/description/environmentSupport/provider，provider 精确为 kind/id/name',
  async run(ctx) {
    const tools = (await ctx.call('GET', '/api/platform/tools')).json
    assert(Array.isArray(tools), JSON.stringify(tools))
    const names = tools.map((tool) => String(tool.name))
    assert(names.includes('task') && !names.includes('compact'), `incorrect tool visibility: ${JSON.stringify(names)}`)
    for (const tool of tools) {
      assertExactFields(tool, ['name', 'description', 'environmentSupport', 'provider'], 'Tool catalog entry')
      assertExactFields(tool.provider, ['kind', 'id', 'name'], 'Tool catalog entry provider')
      assert(tool.provider.kind === 'BUILTIN', 'default stack must not expose independent plugin tools')
    }
  },
})

registerCase({
  id: 'thread.model_request_debug_missing_thread',
  level: 'L1',
  title: 'Model Request Debug 不暴露不存在的 Thread',
  docs: '无 Daemon：POST 对未分配的 Thread UUID 返回 404 not_found + RESOURCE_NOT_FOUND；GET 不受支持（405 validation）',
  async run(ctx) {
    const endpoint = `/api/harness/builtin/threads/${cid()}/model-request-debug`
    await expectHttpError(
      () => ctx.call('POST', endpoint, { model: { modelName: 'MiniMax-M2.7' }, environmentName: null }),
      { status: 404, code: 'not_found', reason: 'RESOURCE_NOT_FOUND' },
    )
    await expectHttpError(() => ctx.call('GET', endpoint), { status: 405, code: 'validation' })
  },
})

registerCase({
  id: 'thread.model_request_debug_draft_settings',
  level: 'L1',
  requires: ['tools'],
  title: 'Model Request Debug 草稿设置只读投影',
  docs: '创建 Thread 需 READY Environment，不发模型请求。POST /api/harness/builtin/threads/{threadId}/model-request-debug 回显草稿 model/environmentName，投影 tools/subagents；无活动 Invocation 时 frozenInvocation 显式为 null；缺 model 或非 canonical environmentName => 400，GET => 405；查询不改变 head/version/nextCommandSequence、不入队命令、不启动 Invocation',
  async run(ctx) {
    const target = await resolveAnyCatalogTarget(ctx)
    assert(target.agent.id, 'ChatSpace session creation requires the Agent UUID')
    const environment = (await listEnvironments(ctx)).find((candidate) => candidate.ready)
    assert(environment, 'model request debug requires a READY Environment')
    assert(
      typeof environment.homeDirectory === 'string' && environment.homeDirectory.startsWith('/'),
      'READY Environment must expose an absolute homeDirectory for cwd validation',
    )
    const space = { id: await ctx.createSpace(`e2e-model-debug-${cid().slice(0, 8)}`) }
    let created
    try {
      created = await createChatSpaceSession(ctx, space.id, {
        idempotencyKey: cid(),
        title: 'model request debug',
        environmentId: environment.id,
        cwd: environment.homeDirectory,
        agentId: target.agent.id,
        contents: null,
      })
      // 不发送 contents，创建没有初始 Turn 的 Thread；只读预览不会调用 Provider。
      await waitForQuiescentThread(ctx, created.threadId, { timeoutMs: 60_000, intervalMs: 100 })
      const before = await getThreadSnapshot(ctx, created.threadId)
      const endpoint = `/api/harness/builtin/threads/${encodeURIComponent(created.threadId)}/model-request-debug`
      const { status, json } = await ctx.call('POST', endpoint, {
        model: target.model,
        environmentName: null,
      })
      assert(status === 200, `model-request-debug status ${status}: ${JSON.stringify(json)}`)
      assert(json?.kind === 'NEXT_REQUEST_PREVIEW', JSON.stringify(json))
      assert(isDeepStrictEqual(json.model, target.model), JSON.stringify(json.model))
      assert(json.environmentName === null, JSON.stringify(json))
      assert(Array.isArray(json.tools) && Array.isArray(json.subagents) && !('skills' in json), JSON.stringify(json))
      assert(json.frozenInvocation === null, JSON.stringify(json.frozenInvocation))
      await expectHttpError(() => ctx.call('POST', endpoint, { environmentName: null }), {
        status: 400,
        code: 'validation',
      })
      await expectHttpError(
        () => ctx.call('POST', endpoint, { model: target.model, environmentName: 'bad/name' }),
        { status: 400, code: 'validation' },
      )
      await expectHttpError(() => ctx.call('GET', endpoint), { status: 405, code: 'validation' })
      const after = await getThreadSnapshot(ctx, created.threadId)
      assert(
        String(after.thread.headEntryId) === String(before.thread.headEntryId)
          && String(after.thread.version) === String(before.thread.version)
          && String(after.thread.nextCommandSequence) === String(before.thread.nextCommandSequence)
          && after.queuedCommands.length === 0
          && after.activeAssistantOutput === null,
        JSON.stringify({ before: before.thread, after: after.thread }),
      )
    } finally {
      if (created) await deleteChatSpaceSession(ctx, space.id, created.sessionId)
    }
  },
})

registerCase({
  id: 'frontend.proxy_model_contract',
  level: 'L1',
  title: 'Frontend 代理 model 契约',
  docs: 'Vite 代理 /api/platform/models 返回 Model UUID 与结构化 config',
  async run(ctx) {
    assert(ctx.vars.frontendUrl, 'frontendUrl required')
    const { json } = await httpJson(ctx.vars.frontendUrl, 'GET', '/api/platform/models')
    const model = listResults(json)[0]
    assert(model?.type === 'MODEL' && model?.providerName && model?.name && model?.config?.defaultVariant, JSON.stringify(model))
    assertExactFields(
      model,
      ['id', 'name', 'type', 'providerName', 'modelId', 'description', 'config', 'version', 'createdAt', 'updatedAt'],
      'ModelDTO(MODEL)',
    )
    canonicalUuid(model.id, 'proxied ModelDTO.id')
    assert(model.group === undefined, 'MODEL wire contract must omit group')
  },
})

/** Free control-plane cases need only one catalog-resolvable builtin Agent and Model. */
async function resolveAnyCatalogTarget(ctx) {
  const agents = listResults((await ctx.call('GET', '/api/platform/agents')).json)
  const models = listResults((await ctx.call('GET', '/api/platform/models')).json)
  for (const agent of agents) {
    if (agent.driver !== 'builtin' || !agent.defaultModelId) continue
    const model = models.find((candidate) => candidate.id === agent.defaultModelId)
    if (model?.name) {
      return { agent, model: {
        modelName: model.name,
        ...(agent.variant == null ? {} : { variant: agent.variant }),
      } }
    }
  }
  throw new Error(`no resolvable Agent/Model in current Catalog: ${JSON.stringify({ agents, models })}`)
}

function compareModel(left, right) {
  return `${left.provider}/${left.name}`.localeCompare(`${right.provider}/${right.name}`)
}
