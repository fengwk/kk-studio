import { readFileSync } from 'node:fs'
import { createServer } from 'node:http'
import path from 'node:path'
import { isDeepStrictEqual } from 'node:util'

import {
  assert,
  assertExactFields,
  expectHttpError,
  httpJson,
  listResults,
  cid,
  sleep,
} from '../lib/http.mjs'
import {
  canonicalUuid,
  createChatSpace,
  createChatSpaceSession,
  getThreadSnapshot,
  submitTurn,
  waitForQuiescentThread,
} from '../lib/harness.mjs'
import { canonicalSeedCatalog, seedCatalogWithVariants } from '../lib/fixtures.mjs'
import {
  cleanupMockCatalog,
  provisionMockCatalog,
  requireReadyEnvironment,
  sseFrame,
} from '../lib/mock-catalog.mjs'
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
  docs: 'GET /api/platform/tools 返回可选工具（含 task，不含内部 job_list 或独立插件工具）；每条目录项精确为 name/description/environmentSupport/provider，provider 精确为 kind/id/name',
  async run(ctx) {
    const tools = (await ctx.call('GET', '/api/platform/tools')).json
    assert(Array.isArray(tools), JSON.stringify(tools))
    const names = tools.map((tool) => String(tool.name))
    assert(names.includes('task') && !names.includes('job_list'), `incorrect tool visibility: ${JSON.stringify(names)}`)
    for (const tool of tools) {
      assertExactFields(tool, ['name', 'description', 'environmentSupport', 'provider'], 'Tool catalog entry')
      assertExactFields(tool.provider, ['kind', 'id', 'name'], 'Tool catalog entry provider')
      assert(tool.provider.kind === 'BUILTIN', 'default stack must not expose independent plugin tools')
    }
  },
})

registerCase({
  id: 'thread.request_summary_missing_thread',
  level: 'L1',
  title: 'Request Summary 不暴露不存在的 Thread',
  docs: '无 Daemon：GET 对未分配的 Thread UUID 返回 404 not_found + RESOURCE_NOT_FOUND；POST 不受支持（405 validation）',
  async run(ctx) {
    const endpoint = `/api/harness/builtin/threads/${cid()}/request-summary`
    await expectHttpError(() => ctx.call('GET', endpoint), {
      status: 404,
      code: 'not_found',
      reason: 'RESOURCE_NOT_FOUND',
    })
    await expectHttpError(() => ctx.call('POST', endpoint), { status: 405, code: 'validation' })
  },
})

registerCase({
  id: 'thread.request_summary_contract',
  level: 'L1',
  requires: ['host-mock', 'tools'],
  title: 'Request Summary 所有权、空闲与进行中消息快照',
  docs: '创建 Thread 需 READY Environment。GET /api/harness/builtin/threads/{threadId}/request-summary 只返回 {messages}：空闲或查看者不是冻结配置所有者时 messages 为 null，进行中时返回 [{role, contentCount}] 具体消息；读取不改变 head/version/nextCommandSequence、不入队命令、不写 Entry 且只调用 Provider 一次。',
  async run(ctx) {
    const suffix = cid().slice(0, 8)
    const marker = `REQUEST-SUMMARY-${suffix}`
    const mock = new HoldOpenMock(marker)
    const catalog = {}
    let space = null
    let sessionId = null
    let threadId = null
    let turnId = null
    let primaryError = null
    try {
      const other = await ctx.createUser()
      const environment = await requireReadyEnvironment(ctx)
      await provisionMockCatalog(ctx, catalog, mock, {
        name: `summary-${suffix}`,
        systemPrompt: 'Reply after the request summary is observed.',
      })
      space = await createChatSpace(ctx, { title: `e2e-request-summary-${suffix}` })
      const created = await createChatSpaceSession(ctx, space.id, {
        idempotencyKey: cid(),
        title: `request-summary-${suffix}`,
        environmentId: environment.id,
        cwd: environment.homeDirectory,
        agentId: catalog.agent.id,
        contents: null,
      })
      sessionId = created.sessionId
      threadId = String(created.threadId)
      await ctx.call(
        'PUT',
        `/api/chat-spaces/${encodeURIComponent(space.id)}/members/${encodeURIComponent(other.user.id)}`,
        { role: 'MEMBER' },
      )
      await waitForQuiescentThread(ctx, threadId, { timeoutMs: 60_000, intervalMs: 100 })
      const endpoint = `/api/harness/builtin/threads/${encodeURIComponent(threadId)}/request-summary`
      const idleBefore = await getThreadSnapshot(ctx, threadId)
      const idle = await ctx.call('GET', endpoint)
      assert(idle.status === 200, `idle request summary status ${idle.status}: ${JSON.stringify(idle.json)}`)
      assertExactFields(idle.json, ['messages'], 'idle request summary')
      assert(idle.json.messages === null, JSON.stringify(idle.json))
      assertSnapshotUnchanged(idleBefore, await getThreadSnapshot(ctx, threadId), 'idle summary read')

      const receipt = await submitTurn(ctx, threadId, {
        idempotencyKey: cid(),
        expectedHeadEntryId: idleBefore.thread.headEntryId,
        agentId: catalog.agent.id,
        contents: [{ type: 'TEXT', text: marker }],
      })
      turnId = receipt.turnId
      await mock.waitForRequest()
      const activeSnapshot = await waitForActiveOutput(ctx, threadId)
      assert(activeSnapshot.activeAssistantOutput !== null, JSON.stringify(activeSnapshot.thread))
      const activeBefore = await getThreadSnapshot(ctx, threadId)
      const active = await ctx.call('GET', endpoint)
      assert(active.status === 200, `active request summary status ${active.status}: ${JSON.stringify(active.json)}`)
      assertExactFields(active.json, ['messages'], 'active request summary')
      assert(Array.isArray(active.json.messages), JSON.stringify(active.json))
      assert(active.json.messages.length === 1, JSON.stringify(active.json))
      assertExactFields(active.json.messages[0], ['role', 'contentCount'], 'active summary message')
      assert(
        isDeepStrictEqual(active.json.messages, [{ role: 'USER', contentCount: 1 }]),
        JSON.stringify(active.json),
      )
      const otherActive = await other.call('GET', endpoint)
      assert(otherActive.status === 200, `non-owner request summary status ${otherActive.status}: ${JSON.stringify(otherActive.json)}`)
      assertExactFields(otherActive.json, ['messages'], 'non-owner request summary')
      assert(otherActive.json.messages === null, JSON.stringify(otherActive.json))
      assertSnapshotUnchanged(activeBefore, await getThreadSnapshot(ctx, threadId), 'active summary read')
      assert(mock.requests.length === 1, `request summary must not call Provider again: ${JSON.stringify(mock.requests)}`)
    } catch (error) {
      primaryError = error
    } finally {
      const cleanupError = await cleanupMockCatalog(ctx, catalog, {
        spaceId: space?.id,
        sessionId,
        threadId,
        turnId,
      })
      primaryError ??= cleanupError
    }
    if (primaryError != null) throw primaryError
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

function assertSnapshotUnchanged(before, after, label) {
  assert(
    String(after.thread.headEntryId) === String(before.thread.headEntryId)
      && String(after.thread.version) === String(before.thread.version)
      && String(after.thread.nextCommandSequence) === String(before.thread.nextCommandSequence)
      && (after.queuedCommands || []).length === (before.queuedCommands || []).length
      && (after.entries || []).length === (before.entries || []).length,
    `${label}: ${JSON.stringify({ before: before.thread, after: after.thread })}`,
  )
}

async function waitForActiveOutput(ctx, threadId) {
  const deadline = Date.now() + 60_000
  let last = null
  while (Date.now() <= deadline) {
    last = await getThreadSnapshot(ctx, threadId)
    if (last.activeAssistantOutput != null) return last
    await sleep(100)
  }
  throw new Error(`thread did not start an active model output: ${JSON.stringify(last?.thread)}`)
}

class HoldOpenMock {
  constructor(marker) {
    this.marker = marker
    this.requests = []
    this.sockets = new Set()
    this.waiters = []
    this.listening = false
    this.base = null
    this.server = createServer((request, response) => {
      void this.handle(request, response)
    })
    this.server.on('connection', (socket) => {
      this.sockets.add(socket)
      socket.once('close', () => this.sockets.delete(socket))
    })
  }

  async start() {
    await new Promise((resolve, reject) => {
      this.server.once('error', reject)
      this.server.listen(0, '127.0.0.1', () => {
        this.server.removeListener('error', reject)
        resolve()
      })
    })
    const address = this.server.address()
    assert(address && typeof address === 'object', 'mock server did not bind an address')
    this.base = `http://127.0.0.1:${address.port}`
    this.listening = true
  }

  baseUrl(suffix = '') {
    assert(this.base, 'mock server is not started')
    return `${this.base}${suffix}`
  }

  waitForRequest(timeoutMs = 30_000) {
    if (this.requests.length > 0) return Promise.resolve()
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('mock provider did not receive a request')), timeoutMs)
      this.waiters.push(() => {
        clearTimeout(timer)
        resolve()
      })
    })
  }

  async handle(request, response) {
    if (request.method !== 'POST' || request.url !== '/v1/chat/completions') {
      response.writeHead(request.method === 'POST' ? 404 : 405, { Connection: 'close' })
      response.end()
      return
    }
    const body = JSON.parse(await readRequestBody(request))
    this.requests.push({ index: this.requests.length + 1, body, outcome: 'held-open' })
    response.writeHead(200, {
      'Content-Type': 'text/event-stream',
      'Cache-Control': 'no-cache',
      Connection: 'keep-alive',
    })
    response.write(
      sseFrame({
        id: `e2e-summary-${this.requests.length}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        choices: [{ index: 0, delta: { role: 'assistant', content: '' }, finish_reason: null }],
      }),
    )
    for (const resolve of this.waiters.splice(0)) resolve()
  }

  async close() {
    for (const socket of this.sockets) socket.destroy()
    this.sockets.clear()
    if (!this.listening) return
    await new Promise((resolve, reject) => {
      this.server.close((error) => (error ? reject(error) : resolve()))
    })
    this.listening = false
  }
}

async function readRequestBody(request) {
  const chunks = []
  for await (const chunk of request) chunks.push(chunk)
  return Buffer.concat(chunks).toString('utf8')
}

function compareModel(left, right) {
  return `${left.provider}/${left.name}`.localeCompare(`${right.provider}/${right.name}`)
}
