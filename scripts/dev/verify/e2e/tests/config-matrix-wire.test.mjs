import assert from 'node:assert/strict'
import test from 'node:test'

import { cases } from '../cases/config-matrix.mjs'
import { modelConfigMatrix } from '../lib/fixtures.mjs'
import { HttpError } from '../lib/http.mjs'

const run = (id, ctx) => {
  const caseDef = cases.find((item) => item.id === id)
  assert.ok(caseDef, `missing case ${id}`)
  return caseDef.run(ctx)
}

test('model matrix consumes resource bodies and cleans up with their versions', async () => {
  // Execute the registered setup, valid model and cleanup against unwrapped responses.
  const calls = []
  const artifacts = []
  const ctx = {
    vars: {},
    writeArtifact: (name, contents) => artifacts.push([name, JSON.parse(contents)]),
    async call(method, path, body) {
      calls.push([method, path, body])
      if (method === 'POST' && path === '/api/platform/providers') {
        return { status: 201, json: { name: 'matrix-provider', version: '3' } }
      }
      if (method === 'POST' && path === '/api/platform/models') {
        assert.equal(body.providerName, 'matrix-provider')
        return { status: 201, json: { name: 'matrix-model', version: '4' } }
      }
      if (method === 'DELETE') return { status: 204, json: null }
      throw new Error(`unexpected call ${method} ${path}`)
    },
  }
  await run('matrix.model.setup_provider', ctx)
  await run('config.model.valid.minimal', ctx)
  await run('matrix.model.teardown_provider', ctx)
  assert.equal(ctx.vars.matrixProviderName, 'matrix-provider')
  assert.equal(artifacts[0][1].name, 'matrix-model')
  assert.deepEqual(calls.filter(([method]) => method === 'DELETE').map(([, path]) => path), [
    '/api/platform/models/matrix-model?expectedVersion=4',
    '/api/platform/providers/matrix-provider?expectedVersion=3',
  ])
})

test('pricing matrix cases verify current API round-trips', async () => {
  const created = []
  const ctx = {
    vars: {},
    writeArtifact: () => {},
    async call(method, path, body) {
      if (method === 'POST' && path === '/api/platform/providers') {
        return { status: 201, json: { name: 'pricing-provider', version: '1' } }
      }
      if (method === 'POST' && path === '/api/platform/models') {
        created.push(body)
        const pricing = body.config.pricing
        return {
          status: 201,
          json: {
            name: body.name,
            version: '2',
            config: {
              ...body.config,
              pricing: pricing && {
                ...pricing,
                rules: pricing.rules.toSorted((left, right) => left.type.localeCompare(right.type)),
              },
            },
          },
        }
      }
      if (method === 'POST' && path === '/api/platform/models/pricing-preview') {
        assert.deepEqual(body.pricing.rules.map((rule) => rule.type), [
          'input_token_range', 'service_tier_multiplier', 'time_multiplier',
        ])
        assert.equal(body.serviceTier, 'batch')
        return {
          status: 200,
          json: {
            activeFrom: null,
            matchedRules: body.pricing.rules,
            rates: { input: '1.250', cacheWriteByTtl: { 3600: '0.9375' } },
          },
        }
      }
      if (method === 'DELETE') return { status: 204, json: null }
      throw new Error(`unexpected call ${method} ${path}`)
    },
  }
  await run('matrix.model.setup_provider', ctx)
  await run('config.model.valid.pricing_rules', ctx)
  await run('config.model.valid.unpriced', ctx)
  await run('matrix.model.teardown_provider', ctx)
  assert.equal(created[0].config.pricing.rules.length, 3)
  assert.equal(created[1].config.pricing, null)
})

test('Model pricing fixture uses current rules and date plans, and distinguishes unpriced from zero', () => {
  const rows = new Map(modelConfigMatrix().map((row) => [row.id, row]))
  const pricing = rows.get('valid.pricing_rules').build().pricing
  assert.deepEqual(Object.keys(pricing).sort(), ['base', 'changes', 'rules'])
  assert.deepEqual(
    pricing.rules.map((rule) => rule.type),
    ['input_token_range', 'time_multiplier', 'service_tier_multiplier'],
  )
  assert.equal(pricing.rules[0].input, '2')
  assert.equal(pricing.rules[1].factor, '1.25')
  assert.equal(pricing.rules[2].factor, '0.5')
  assert.equal(pricing.changes[0].from, '2030-01-01')
  assert.equal(rows.get('valid.unpriced').build().pricing, null)
})

function rejectedPermissions({ cliPermissions = ['READ'] }) {
  if (new Set(cliPermissions).size !== cliPermissions.length
    || cliPermissions.some(value => !['READ', 'COLLABORATE'].includes(value))) {
    return 'cliPermissions must contain distinct supported permissions'
  }
}

test('agent matrix consumes resource and list bodies for setup and cleanup', async () => {
  // Only the failed row's own agent may be removed during teardown.
  const deletes = []
  const archives = []
  const rejections = []
  const deletedAgents = new Set()
  const agents = new Map()
  const modelId = '1'
  const leftoverId = '2'
  const createdId = '3'
  const failedId = '4'
  let failRoundTrip = false
  let failedCreateResponse
  const ctx = {
    vars: {},
    writeArtifact: () => {},
    async call(method, path, body) {
      if (method === 'POST' && path === '/api/platform/providers') {
        return { status: 201, json: { name: 'provider', version: '1' } }
      }
      if (method === 'POST' && path === '/api/platform/models') {
        assert.equal(body.providerName, 'provider')
        return { status: 201, json: { id: modelId, name: 'model', version: '2' } }
      }
      if (method === 'POST' && path === '/api/platform/agents') {
        const { name, driver, defaultModelId, variant, tools, cliPermissions = ['READ'], subagentIds } = body
        assert.equal(defaultModelId, modelId)
        assert.deepEqual(body.launchArgs, [])
        assert.ok(!('config' in body) && !('execution' in body) && !('skills' in body))
        if (subagentIds.includes(null)) {
          assert.deepEqual(subagentIds, [null])
          throw new HttpError(400, JSON.stringify({ code: 'validation', detail: 'subagentIds[0] is required' }), path)
        }
        const permissionError = rejectedPermissions(body)
        if (permissionError) {
          rejections.push(permissionError)
          throw new HttpError(400, JSON.stringify({ code: 'validation', detail: permissionError }), path)
        }
        const agent = { id: createdId, name, driver, defaultModelId, variant, tools, cliPermissions, subagentIds, version: '3' }
        if (failRoundTrip) {
          agent.id = failedId
          agent.variant = 'unexpected'
          failedCreateResponse = agent
        }
        agents.set(agent.id, structuredClone(agent))
        return { status: 201, json: agent }
      }
      if (method === 'GET' && path === '/api/platform/agents') {
        return {
          status: 200,
          json: [
            ...(!deletedAgents.has(leftoverId) ? [{ id: leftoverId, name: 'ag-leftover', version: '4' }] : []),
            ...structuredClone([...agents.values()].filter((agent) => !deletedAgents.has(agent.id))),
          ],
        }
      }
      if (method === 'DELETE') {
        deletes.push(path)
        deletedAgents.add(path.slice('/api/platform/agents/'.length).split('?')[0])
        return { status: 204, json: null }
      }
      throw new Error(`unexpected call ${method} ${path}`)
    },
  }
  await run('matrix.agent.setup_model', ctx)
  await run('config.agent.valid.empty_lists', ctx)
  deletedAgents.clear()
  await run('config.agent.valid.write_only', ctx)
  for (const id of ['blank_cli', 'lowercase_cli', 'preset_cli', 'duplicate_cli', 'unknown_cli']) {
    await run(`config.agent.invalid.${id}`, ctx)
  }
  await run('config.agent.invalid.null_subagent', ctx)
  failRoundTrip = true
  await assert.rejects(run('config.agent.valid.empty_lists', ctx), /must round-trip/)
  agents.get(failedId).version = '5'
  assert.equal(failedCreateResponse.version, '3')
  await run('matrix.agent.teardown_model', ctx)
  assert.equal(deletedAgents.has(leftoverId), false)
  assert.equal(archives.length, 0)
  assert.deepEqual(rejections, Array(5).fill('cliPermissions must contain distinct supported permissions'))
  assert.deepEqual(deletes, [
    `/api/platform/agents/${createdId}?expectedVersion=3`,
    `/api/platform/agents/${createdId}?expectedVersion=3`,
    `/api/platform/agents/${failedId}?expectedVersion=5`,
    '/api/platform/models/model?expectedVersion=2',
    '/api/platform/providers/provider?expectedVersion=1',
  ])
})
