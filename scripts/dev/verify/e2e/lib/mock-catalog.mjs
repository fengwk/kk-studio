/** 把 case 内自建的宿主 Provider mock 接入 Studio，并按依赖顺序清理。 */

import { baseModelConfig, deleteAgentFixture, encodePathTail } from './fixtures.mjs'
import {
  deleteChatSpaceSession,
  getThreadSnapshot,
  listEnvironments,
  waitForQuiescentThread,
} from './harness.mjs'
import { allowHostMockLoopback } from './host-mock-settings.mjs'
import { assert, canonicalId, cid } from './http.mjs'

/** ChatSpace Session 的 cwd 校验要求一个 READY Environment。 */
export async function requireReadyEnvironment(ctx) {
  const environment = (await listEnvironments(ctx)).find(
    (item) => item.status === 'READY',
  )
  assert(environment, 'ChatSpace Session creation requires a READY Environment for cwd validation')
  assert(
    typeof environment.homeDirectory === 'string' && environment.homeDirectory.startsWith('/'),
    'READY Environment must expose an absolute homeDirectory for cwd validation',
  )
  return environment
}

/**
 * 放行宿主 loopback、启动 mock 并创建 Provider / Model / Agent。
 *
 * 每建成一项就写入 `catalog`，中途失败时 `cleanupMockCatalog` 仍能清理已建成的部分。
 */
export async function provisionMockCatalog(
  ctx,
  catalog,
  mock,
  { name, systemPrompt, tools = [], outputLimit = 128, abilities },
) {
  catalog.mock = mock
  catalog.restoreHostMockLoopback = await allowHostMockLoopback(ctx)
  await mock.start()
  const provider = (
    await ctx.call('POST', '/api/platform/providers', {
      name: `e2e-provider-${name}`,
      description: 'Local OpenAI-compatible SSE mock.',
      providerType: 'openai',
      baseUrl: mock.baseUrl('/v1'),
      credential: { operation: 'SET', value: `e2e-${name}` },
      modelCallTimeoutMillis: '30000',
      modelCallIdleTimeoutMillis: '10000',
    })
  ).json
  assert(provider?.name && provider?.version, JSON.stringify(provider))
  catalog.provider = provider
  const model = (
    await ctx.call('POST', '/api/platform/models', {
      type: 'MODEL',
      providerName: provider.name,
      name: `e2e-model-${name}`,
      modelId: `wire-${name}`,
      description: 'Local mock E2E model.',
      config: baseModelConfig({ limit: { context: 4096, output: outputLimit }, abilities }),
    })
  ).json
  assert(model?.providerName === provider.name && model?.name, JSON.stringify(model))
  canonicalId(model.id, 'model.id')
  catalog.model = model
  const agent = (
    await ctx.call('POST', '/api/platform/agents', {
      name: `e2e-agent-${name}`,
      description: 'Local mock E2E agent.',
      systemPrompt,
      driver: 'builtin',
      defaultModelId: model.id,
      variant: 'default',
      tools,
      skillIds: [],
      useProjectSkills: false,
      allowDelegation: false,
      subagentIds: [],
      launchArgs: [],
    })
  ).json
  assert(
    agent?.name && agent.driver === 'builtin' && agent.defaultModelId === model.id,
    JSON.stringify(agent),
  )
  canonicalId(agent.id, 'agent.id')
  catalog.agent = agent
}

/** 停止仍活动的 Thread，删除 Session 与目录资源；每步独立执行，有失败时写入产物并返回汇总错误，否则返回 null。 */
export async function cleanupMockCatalog(ctx, catalog, { spaceId, sessionId, threadId }) {
  const errors = []
  const step = async (label, action) => {
    try {
      await action()
    } catch (error) {
      errors.push(`${label}: ${error?.message || String(error)}`)
    }
  }
  await step('stop active thread', async () => {
    if (!threadId) return
    const snapshot = await getThreadSnapshot(ctx, threadId)
    if (
      snapshot.thread.status === 'IDLE'
      && snapshot.queuedCommands.length === 0
      && snapshot.activeAssistantOutput === null
    ) {
      return
    }
    assert(snapshot.activeControlId, 'active controlId required to stop the thread')
    const { status, json } = await ctx.call(
      'POST',
      `/api/harness/threads/${encodeURIComponent(threadId)}/stop`,
      { controlId: snapshot.activeControlId, stopRequestId: cid(), expectedVersion: snapshot.thread.version },
    )
    assert(status === 202, `stop status ${status}: ${JSON.stringify(json)}`)
    await waitForQuiescentThread(ctx, threadId, { timeoutMs: 60_000, intervalMs: 100 })
  })
  await step('mock server', () => catalog.mock?.close())
  await step('ChatSpace Session', async () => {
    if (spaceId && sessionId) await deleteChatSpaceSession(ctx, spaceId, sessionId)
  })
  const { agent, model, provider } = catalog
  await step('agent', async () => {
    if (agent) await deleteAgentFixture(ctx, agent.name)
  })
  await step('model', async () => {
    if (model) {
      await ctx.call(
        'DELETE',
        `/api/platform/models/${encodePathTail(model.name)}?expectedVersion=${encodeURIComponent(model.version)}`,
      )
    }
  })
  await step('provider', async () => {
    if (provider) {
      await ctx.call(
        'DELETE',
        `/api/platform/providers/${encodeURIComponent(provider.name)}?expectedVersion=${encodeURIComponent(provider.version)}`,
      )
    }
  })
  await step('restore host-mock outbound allowlist', () => catalog.restoreHostMockLoopback?.())
  if (errors.length === 0) return null
  const message = `E2E cleanup failed: ${errors.join(' | ')}`
  try {
    ctx.writeArtifact('cleanup-errors.txt', `${message}\n`)
  } catch {
    // 诊断写入失败不得遮蔽清理错误。
  }
  return new Error(message)
}

export function sseFrame(payload) {
  return `data: ${JSON.stringify(payload)}\n\n`
}
