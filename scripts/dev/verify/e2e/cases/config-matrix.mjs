import { assert, canonicalId, expectHttpError, cid } from '../lib/http.mjs'
import {
  agentConfigMatrix,
  baseModelConfig,
  encodePathTail,
  modelConfigMatrix,
  providerCreateBody,
} from '../lib/fixtures.mjs'
import { createCaseAdder } from '../lib/registry.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)

/**
 * 为每个矩阵行注册独立 case，报告里逐条 PASS/FAIL。
 * 共享一个临时 provider，在第一个 case 创建，最后一个 case 删除。
 */
let sharedProviderName = null
let sharedProviderExpectedVersion = null
let sharedModelRefForAgent = null
let sharedModelIdForAgent = null
let sharedModelVersionForAgent = null

registerCase({
  id: 'matrix.model.setup_provider',
  level: 'L1',
  title: '配置矩阵前置：创建临时 Provider',
  docs: '供 config.model.* 复用，避免每行都建 provider',
  async run(ctx) {
    const { json } = await ctx.call('POST', '/api/platform/providers', providerCreateBody(`mx-${cid().slice(0, 6)}`))
    const provider = json
    sharedProviderName = String(provider.name)
    sharedProviderExpectedVersion = String(provider.version)
    ctx.vars.matrixProviderName = sharedProviderName
  },
})

for (const row of modelConfigMatrix()) {
  registerCase({
    id: `config.model.${row.id}`,
    level: 'L1',
    title: `Model config 矩阵：${row.title}`,
    docs: `期望 ${row.ok ? '成功创建' : `失败 ${row.expectStatus || 400} ${row.expectCode}`}；${row.messageIncludes || ''}`,
    async run(ctx) {
      assert(sharedProviderName, 'matrix provider missing; ensure matrix.model.setup_provider runs first')
      const body = row.rawBody
        ? {
            type: 'MODEL',
            providerName: sharedProviderName,
            name: `mx-${row.id}-${cid().slice(0, 4)}`,
            modelId: `wire-${row.id}`,
            description: row.title,
          }
        : {
            type: 'MODEL',
            providerName: sharedProviderName,
            name: `mx-${row.id}-${cid().slice(0, 4)}`,
            modelId: `wire-${row.id}`,
            description: row.title,
            config: row.build(),
          }
      if (row.ok) {
        const { status, json } = await ctx.call('POST', '/api/platform/models', body)
        assert([200, 201].includes(status), `status ${status}`)
        const model = json
        assert(model?.name, JSON.stringify(json))
        try {
          if (row.id === 'valid.pricing_rules') {
            await assertPricingRules(ctx, model.config?.pricing)
          } else if (row.id === 'valid.unpriced') {
            assert(model.config?.pricing === null, 'unpriced Model must round-trip pricing=null')
          }
          ctx.writeArtifact(`model-${row.id}.json`, JSON.stringify(model, null, 2))
        } finally {
          await ctx.call(
            'DELETE',
            `/api/platform/models/${encodePathTail(model.name)}?expectedVersion=${encodeURIComponent(model.version)}`,
          )
        }
      } else {
        const err = await expectHttpError(() => ctx.call('POST', '/api/platform/models', body), {
          status: row.expectStatus || 400,
          code: row.expectCode,
          messageIncludes: row.messageIncludes,
        })
        ctx.writeArtifact(`model-${row.id}-error.txt`, String(err.body))
      }
    },
  })
}

async function assertPricingRules(ctx, pricing) {
  const types = 'input_token_range,service_tier_multiplier,time_multiplier'
  assert(
    pricing
      && Object.keys(pricing).sort().join(',') === 'base,changes,rules'
      && pricing.rules.map((rule) => rule.type).join(',') === types
      && pricing.changes[0]?.from === '2030-01-01',
    'Model must round-trip current pricing rules and date plan',
  )
  const { json: preview } = await ctx.call('POST', '/api/platform/models/pricing-preview', {
    pricing,
    inputTokens: 125000,
    serviceTier: 'batch',
    requestedAt: Date.parse('2027-01-04T10:00:00Z'),
  })
  assert(
    preview.activeFrom === null
      && preview.matchedRules.map((rule) => rule.type).join(',') === types
      && preview.rates?.input === '1.250'
      && preview.rates.cacheWriteByTtl?.['3600'] === '0.9375',
    'preview must apply the input range, service tier and UTC weekday multipliers to the previous definition',
  )
}

registerCase({
  id: 'matrix.model.teardown_provider',
  level: 'L1',
  title: '配置矩阵收尾：删除临时 Provider',
  docs: '删除 matrix.model.setup_provider 创建的 provider',
  async run(ctx) {
    if (sharedProviderName) {
      await ctx.call(
        'DELETE',
        `/api/platform/providers/${encodeURIComponent(sharedProviderName)}?expectedVersion=${encodeURIComponent(sharedProviderExpectedVersion)}`,
      )
      sharedProviderName = null
      sharedProviderExpectedVersion = null
    }
  },
})

registerCase({
  id: 'matrix.agent.setup_model',
  level: 'L1',
  title: 'Agent 配置矩阵前置：创建临时 Model',
  docs: '基于 seed provider 或新建 provider 建一个合法 model',
  async run(ctx) {
    ctx.vars.agentMatrixIds = new Set()
    const { json: pCreate } = await ctx.call(
      'POST',
      '/api/platform/providers',
      providerCreateBody(`ag-${cid().slice(0, 6)}`),
    )
    const provider = pCreate
    const providerName = String(provider.name)
    ctx.vars.agentMatrixProviderName = providerName
    ctx.vars.agentMatrixProviderExpectedVersion = String(provider.version)
    const { json: mCreate } = await ctx.call('POST', '/api/platform/models', {
      type: 'MODEL',
      providerName,
      name: `agent-matrix-model-${cid().slice(0, 4)}`,
      modelId: 'wire-agent-matrix',
      description: 'for agent matrix',
      config: baseModelConfig(),
    })
    const model = mCreate
    assert(model?.id, `agent matrix model id missing: ${JSON.stringify(model)}`)
    sharedModelRefForAgent = model.name
    sharedModelIdForAgent = String(model.id)
    sharedModelVersionForAgent = String(model.version)
    ctx.vars.agentMatrixModel = sharedModelRefForAgent
    ctx.vars.agentMatrixModelId = sharedModelIdForAgent
  },
})

async function cleanupMatrixAgents(ctx, ids) {
  if (!ids.size) return
  const { json } = await ctx.call('GET', '/api/platform/agents')
  assert(Array.isArray(json), 'Agent list must be an array during cleanup')
  for (const agent of json) {
    if (!ids.has(agent.id)) continue
    await ctx.call('DELETE', `/api/platform/agents/${agent.id}?expectedVersion=${encodeURIComponent(agent.version)}`)
    ctx.vars.agentMatrixIds.delete(agent.id)
  }
}

for (const row of agentConfigMatrix()) {
  registerCase({
    id: `config.agent.${row.id}`,
    level: 'L1',
    title: `Agent config 矩阵：${row.title}`,
    docs: `期望 ${row.ok ? '成功创建 agent' : `失败 ${row.expectStatus || 400} ${row.expectCode}`}`,
    async run(ctx) {
      assert(sharedModelRefForAgent, 'agent matrix model missing')
      const body = {
        name: `ag-${row.id}-${cid().slice(0, 4)}`,
        description: row.title,
        systemPrompt: 'e2e',
        driver: 'builtin',
        defaultModelId: sharedModelIdForAgent,
        variant: 'default',
        tools: [],
        skillIds: [],
        useProjectSkills: false,
        allowDelegation: false,
        subagentIds: [],
        launchArgs: [],
        ...row.build(),
      }
      const create = async () => {
        const result = await ctx.call('POST', '/api/platform/agents', body)
        ctx.vars.agentMatrixIds.add(canonicalId(result.json?.id, 'agent.id'))
        return result
      }
      if (row.ok) {
        const { status, json } = await create()
        assert([200, 201].includes(status), `status ${status} ${JSON.stringify(json)}`)
        const agent = json
        assert(agent?.name, JSON.stringify(json))
        assert(
          agent.driver === 'builtin'
            && String(agent.defaultModelId) === sharedModelIdForAgent
            && agent.variant === 'default'
            && Array.isArray(agent.tools)
            && Array.isArray(agent.skillIds)
            && typeof agent.useProjectSkills === 'boolean'
            && Array.isArray(agent.subagentIds),
          `created Agent must round-trip flat builtin fields: ${JSON.stringify(agent)}`,
        )
        if (typeof row.assertCreated === 'function') row.assertCreated(agent)
        ctx.writeArtifact(`agent-${row.id}.json`, JSON.stringify(agent, null, 2))
        await cleanupMatrixAgents(ctx, new Set([agent.id]))
      } else {
        const err = await expectHttpError(create, {
          status: row.expectStatus || 400,
          code: row.expectCode,
          messageIncludes: row.messageIncludes,
        })
        ctx.writeArtifact(`agent-${row.id}-error.txt`, String(err.body))
      }
    },
  })
}

registerCase({
  id: 'matrix.agent.teardown_model',
  level: 'L1',
  title: 'Agent 配置矩阵收尾：删除临时 Model/Provider',
  docs: '按当前 version 删除本轮残留 Agent，再清理 matrix.agent.setup_model 资源',
  async run(ctx) {
    if (ctx.vars.agentMatrixIds) await cleanupMatrixAgents(ctx, ctx.vars.agentMatrixIds)
    if (sharedModelRefForAgent) {
      await ctx.call(
        'DELETE',
        `/api/platform/models/${encodePathTail(sharedModelRefForAgent)}?expectedVersion=${encodeURIComponent(sharedModelVersionForAgent)}`,
      )
      sharedModelRefForAgent = null
      sharedModelIdForAgent = null
      sharedModelVersionForAgent = null
    }
    if (ctx.vars.agentMatrixProviderName) {
      await ctx.call(
        'DELETE',
        `/api/platform/providers/${encodeURIComponent(ctx.vars.agentMatrixProviderName)}?expectedVersion=${encodeURIComponent(
          ctx.vars.agentMatrixProviderExpectedVersion,
        )}`,
      )
      ctx.vars.agentMatrixProviderName = null
      ctx.vars.agentMatrixProviderExpectedVersion = null
    }
  },
})
