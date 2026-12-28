import assert from 'node:assert/strict'
import { mkdtempSync, readdirSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { ALL_CASES, caseEnabled, getCase, parseArgs as parseApiArgs } from '../run-matrix.mjs'
import { parseArgs as parseUiArgs } from '../ui-smoke.mjs'
import { REPO_ROOT } from '../../../lib/repo-root.mjs'
import {
  REAL_MODEL_DEFINITIONS,
  MINIMAX_ANTHROPIC_M3,
} from '../lib/real-models.mjs'

test('real case 模块显式导出 case 数组', async () => {
  // 矩阵行展开后仍可独立导入，不依赖全局注册顺序。
  const { cases } = await import('../cases/real.mjs')
  assert.ok(cases.length > 0)
  assert.ok(cases.every((entry) => entry.requires instanceof Set))
})

test('四指定模型声明式定义与 MINIMAX_ANTHROPIC_M3 契约值严格对齐', () => {
  // 测试意图：验证单一真相源导出的四个真实模型及 MiniMax M3 契约字段完整、命名一致，与公共 seed/credential 契约完全吻合。
  assert.equal(REAL_MODEL_DEFINITIONS.length, 4)

  const expected = [
    {
      idSuffix: 'google_gemini',
      title: 'Google Gemini',
      providerName: 'google',
      modelName: 'gemini-3.8-flash',
      variant: 'minimal',
      variants: ['minimal', 'low', 'medium', 'high'],
      providerType: 'google',
      imageInput: true,
    },
    {
      idSuffix: 'openai_responses',
      title: 'OpenAI Responses',
      providerName: 'openai',
      modelName: 'gpt-6-luna',
      variant: 'off',
      variants: ['off', 'low', 'medium', 'high', 'xhigh', 'max'],
      providerType: 'openai_responses',
      imageInput: true,
    },
    {
      idSuffix: 'minimax_anthropic',
      title: 'MiniMax Anthropic',
      providerName: 'minimax-anthropic',
      modelName: 'MiniMax-M3',
      variant: 'off',
      variants: ['off', 'minimal', 'low', 'medium', 'high'],
      providerType: 'anthropic',
      imageInput: true,
    },
    {
      idSuffix: 'deepseek_chat',
      title: 'DeepSeek Chat',
      providerName: 'deepseek',
      modelName: 'deepseek-v4.1-flash',
      variant: 'off',
      variants: ['off', 'low', 'high', 'max'],
      providerType: 'openai',
    },
  ]

  assert.deepEqual(REAL_MODEL_DEFINITIONS, expected)
  assert.equal(MINIMAX_ANTHROPIC_M3, REAL_MODEL_DEFINITIONS[2])
})

test('真实图片用例仅注册给 seed 声明 IMAGE 输入的模型', () => {
  // 用 seed 目录对照矩阵，防止图片能力与付费、存储、工具门禁漂移。
  const catalog = JSON.parse(readFileSync(path.join(REPO_ROOT,
    'server/platform/runtime/src/test/resources/fun/fengwk/kkstudio/platform/harness/persistence/postgresql/pi-model-catalog.json'), 'utf8'))
  const imageModels = REAL_MODEL_DEFINITIONS.filter((def) => {
    const model = catalog.find((entry) => entry.provider === def.providerName && entry.name === def.modelName)
    assert.ok(model, `missing seed model: ${def.modelName}`)
    return model.config.abilities.inputModalities.includes('IMAGE')
  })
  const directCases = ALL_CASES.filter((entry) => entry.id.startsWith('real.image_input.'))
  assert.deepEqual(directCases.map((entry) => entry.id), imageModels.map((def) => `real.image_input.${def.idSuffix}`))
  for (const entry of directCases) {
    assert.equal(entry.level, 'L2')
    assert.deepEqual([...entry.requires].sort(), ['real', 'storage'])
  }
  const readCases = ALL_CASES.filter((entry) => entry.id.startsWith('real.tool_read_image.'))
  assert.deepEqual(readCases.map((entry) => entry.id), imageModels.map((def) => `real.tool_read_image.${def.idSuffix}`))
  for (const entry of readCases) {
    assert.equal(entry.level, 'L2')
    assert.deepEqual([...entry.requires].sort(), ['real', 'storage', 'tools'])
  }
})

test('ui-smoke 必须引用共享契约且杜绝硬编码裸露的 MiniMax 供应商与模型字面量', () => {
  // 测试意图：锁定 UI smoke 与四模型契约的依赖关系，防止 ui-smoke.mjs 再次硬编码 minimax-anthropic / MiniMax-M3 字符串字面量造成契约漂移。
  const uiSmokePath = path.join(REPO_ROOT, 'scripts/dev/verify/e2e/ui-smoke.mjs')
  const content = readFileSync(uiSmokePath, 'utf8')

  // 1. 必须从 lib/real-models.mjs 导入 MINIMAX_ANTHROPIC_M3
  assert.match(
    content,
    /import\s*\{[^}]*MINIMAX_ANTHROPIC_M3[^}]*\}\s*from\s*['"]\.\/lib\/real-models\.mjs['"]/,
    'ui-smoke.mjs must import MINIMAX_ANTHROPIC_M3 from ./lib/real-models.mjs',
  )

  // 2. 源码中所有字符串字面量与模板字面量片段均不得包含裸露的 minimax-anthropic 或 MiniMax-M3
  const stringLiteralRegex = /(['"`])(?:(?!\1)[^\\]|\\.)*\1/g
  const stringLiterals = content.match(stringLiteralRegex) || []
  assert.ok(stringLiterals.length > 0, 'must find string literals in ui-smoke.mjs')

  for (const literal of stringLiterals) {
    assert.equal(
      literal.includes('minimax-anthropic'),
      false,
      `ui-smoke.mjs must not contain bare 'minimax-anthropic' literal: ${literal}`,
    )
    assert.equal(
      literal.includes('MiniMax-M3'),
      false,
      `ui-smoke.mjs must not contain bare 'MiniMax-M3' literal: ${literal}`,
    )
  }

  // 3. 预检、Agent 配置和 selector 都从已解析的 UI 模型派生。
  assert.match(content, /requireRealUiModel\(args\.backendUrl, args\.realModel\)/)
  assert.match(content, /defaultModelId: realModel\.id, variant: args\.realModel\.variant/)
  assert.match(content, /hasText: `\$\{args\.realModel\.modelName\} \(\$\{args\.realModel\.variant\}\)`/)
})

const sharedRealIds = ['real.stop_partial_continue', 'branch.same_session_new_thread', 'real.task_delegation', 'tool.read_turn']

function expectedModelIds(def) {
  const kinds = ['text_cache', 'reasoning_levels', ...(def.imageInput ? ['image_input', 'tool_read_image'] : [])]
  return kinds.map((kind) => `real.${kind}.${def.idSuffix}`)
}

test('real selection narrows API inventory and uses the same model in UI, preserving opt-in capability gates', () => {
  const select = (...flags) => {
    const args = parseApiArgs(flags)
    return ALL_CASES.filter((c) => caseEnabled(c, args) && c.requires.has('real')).map((c) => c.id).sort()
  }
  const optIns = ['--with-branch', '--with-tools', '--with-storage']
  for (const def of REAL_MODEL_DEFINITIONS) {
    const flags = ['--real-model', def.idSuffix]
    assert.equal(parseUiArgs(flags).realModel, parseApiArgs(flags).realModel)
    assert.deepEqual(select(...flags, ...optIns), [...expectedModelIds(def), ...sharedRealIds].sort())
    assert.deepEqual(select(...flags), [`real.reasoning_levels.${def.idSuffix}`, 'real.stop_partial_continue', `real.text_cache.${def.idSuffix}`])
  }
  assert.deepEqual(select('--with-tools', '--with-storage'), [])
  assert.deepEqual(
    select('--real', '--with-storage'),
    [
      ...REAL_MODEL_DEFINITIONS.flatMap((def) => [
        ...(def.imageInput ? [`real.image_input.${def.idSuffix}`] : []),
        `real.reasoning_levels.${def.idSuffix}`,
        `real.text_cache.${def.idSuffix}`,
      ]),
      'real.stop_partial_continue',
    ].sort(),
  )
  assert.equal(parseUiArgs([]).real, false)
  assert.equal(parseUiArgs(['--real']).realModel, MINIMAX_ANTHROPIC_M3)
  assert.deepEqual(select('--real', ...optIns), [...REAL_MODEL_DEFINITIONS.flatMap(expectedModelIds), ...sharedRealIds].sort())
})

/** Agent creation rejects a body that omits any of these non-null fields. */
const requiredAgentFields = ['name', 'driver', 'tools', 'skillIds', 'useProjectSkills', 'allowDelegation', 'subagentIds', 'launchArgs']

test('every real case sends all required Agent fields', async () => {
  const stopBeforeExecution = new Error('fixture stops after agent creation')
  const modelId = '00000000-0000-4000-8000-000000000001'
  const childId = '00000000-0000-4000-8000-000000000002'
  for (const def of REAL_MODEL_DEFINITIONS) {
    for (const id of [...expectedModelIds(def), ...sharedRealIds.filter((id) => id !== 'tool.read_turn')]) {
      const created = []
      await assert.rejects(getCase(id).run({
        realModel: def,
        vars: {},
        async call(method, route, body) {
          if (method === 'GET' && route === '/api/platform/providers') {
            return { json: [{ name: def.providerName, providerType: def.providerType, baseUrl: 'http://fixture.invalid', credential: { configured: true } }] }
          }
          if (method === 'GET' && route === '/api/platform/models') {
            const abilities = { inputModalities: def.imageInput ? ['TEXT', 'IMAGE'] : ['TEXT'] }
            return { json: [{ id: modelId, name: def.modelName, config: { abilities, variants: def.variants.map((id) => ({ id })) } }] }
          }
          if (method === 'GET' && route === '/api/platform/agents') return { json: [] }
          assert.equal(`${method} ${route}`, 'POST /api/platform/agents')
          created.push(body)
          // Delegation creates a child before its parent; let the child through to reach the parent.
          if (id === 'real.task_delegation' && created.length === 1) {
            return { status: 201, json: { ...body, id: childId, version: '0' } }
          }
          throw stopBeforeExecution
        },
      }), (error) => error === stopBeforeExecution, id)
      assert.equal(created.length, id === 'real.task_delegation' ? 2 : 1, id)
      for (const body of created) {
        for (const field of requiredAgentFields) assert.ok(body[field] != null, `${id} must send ${field}`)
        assert.deepEqual(body.launchArgs, [])
      }
      if (id === 'real.task_delegation') assert.deepEqual(created[1].subagentIds, [childId])
      if (id.startsWith('real.image_input.')) assert.deepEqual(created[0].tools, [])
      if (id.startsWith('real.tool_read_image.')) assert.deepEqual(created[0].tools, ['read'])
    }
  }
})

test('real.tool_read_image reads RED_PNG via read tool, approves WAITING_APPROVAL, and requires a succeeded image tool_result', async (t) => {
  const directory = mkdtempSync(path.join(tmpdir(), 'e2e-real-image-'))
  const previousRoot = process.env.DAEMON_ENV_ROOT
  process.env.DAEMON_ENV_ROOT = directory
  t.after(() => {
    if (previousRoot === undefined) delete process.env.DAEMON_ENV_ROOT
    else process.env.DAEMON_ENV_ROOT = previousRoot
    rmSync(directory, { recursive: true, force: true })
  })

  const runWithToolResult = async (toolResult) => {
    const modelId = '00000000-0000-4000-8000-00000000a001'
    const envId = '00000000-0000-4000-8000-000000001001'
    const agentId = '00000000-0000-4000-8000-000000002001'
    const spaceId = '00000000-0000-4000-8000-000000003001'
    const sessionId = '00000000-0000-4000-8000-000000004001'
    const threadId = '00000000-0000-4000-8000-000000005001'
    const entryId = '00000000-0000-4000-8000-000000006001'
    const commandId = '00000000-0000-4000-8000-000000007001'
    const controlId = '00000000-0000-4000-8000-000000008001'
    const invId = '00000000-0000-4000-8000-000000009001'
    let approved = false
    let sessionBody = null
    let writtenPngSize = 0
    const usage = {
      inputTokens: 100, outputTokens: 20, cacheReadTokens: 0, cacheWriteTokens: 0,
      cacheWriteByTtl: null, reasoningTokens: null, providerTotalTokens: null,
    }
    const handle = async (method, route, body) => {
      if (route === '/api/platform/providers') {
        return { status: 200, json: [{ name: 'minimax-anthropic', providerType: 'anthropic', baseUrl: 'https://provider.invalid', credential: { configured: true } }] }
      }
      if (route === '/api/platform/models') {
        return { status: 200, json: [{ id: modelId, name: 'MiniMax-M3', config: { abilities: { inputModalities: ['TEXT', 'IMAGE'] }, variants: [{ id: 'off' }, { id: 'minimal' }, { id: 'low' }, { id: 'medium' }, { id: 'high' }] } }] }
      }
      if (method === 'POST' && route === '/api/platform/agents') {
        assert.deepEqual(body.tools, ['read'])
        return { status: 201, json: { id: agentId, name: body.name, version: '0' } }
      }
      if (route === '/api/platform/agents') return { status: 200, json: [] }
      if (route === '/api/platform/environments') {
        return { status: 200, json: [{ id: envId, name: 'tool-e2e', status: 'READY', statusExpiresAt: null }] }
      }
      if (method === 'PUT' && route.startsWith(`/api/chat-spaces/${spaceId}/`)) return { status: 204, json: null }
      if (method === 'POST' && route === `/api/chat-spaces/${spaceId}/sessions`) {
        sessionBody = body
        const pngs = readdirSync(directory).filter((name) => name.endsWith('.png'))
        assert.equal(pngs.length, 1)
        writtenPngSize = readFileSync(path.join(directory, pngs[0])).length
        return { status: 200, json: { sessionId, threadId, initialCommandId: commandId, treeVersion: '1' } }
      }
      if (route === `/api/chat-spaces/${spaceId}/tree`) return { status: 200, json: { treeVersion: '1', groups: [], sessions: [] } }
      if (route === '/api/chat-spaces') return { status: 200, json: [{ id: spaceId, version: '1', archivedAt: null }] }
      if (method === 'DELETE') return { status: 204, json: null }
      if (method === 'PUT' && route === `/api/harness/threads/${threadId}/tool-invocations/${invId}/approval`) {
        assert.equal(body.controlId, controlId)
        assert.equal(body.decision, 'ALLOW')
        approved = true
        return { status: 200, json: { id: invId, status: 'READY' } }
      }
      if (route === `/api/harness/threads/${threadId}`) {
        if (!approved) {
          return {
            status: 200,
            json: {
              thread: { threadId, sessionId, headEntryId: entryId, parentThreadId: null, rootThreadId: threadId, yoloEnabled: false, name: 'img', version: '0', executionControl: 'RUNNABLE', status: 'RUNNING' },
              activeControlId: controlId, activeAssistantOutput: null, queuedCommands: [],
              toolInvocations: [{ id: invId, toolName: 'read', status: 'WAITING_APPROVAL' }],
              entries: [],
            },
          }
        }
        return {
          status: 200,
          json: {
            thread: { threadId, sessionId, headEntryId: entryId, parentThreadId: null, rootThreadId: threadId, yoloEnabled: false, name: 'img', version: '1', executionControl: 'RUNNABLE', status: 'IDLE' },
            activeControlId: null, activeAssistantOutput: null, queuedCommands: [], toolInvocations: [],
            entries: [
              ...(toolResult ? [{ entryId, entryType: 'MESSAGE', payload: { message: { role: 'TOOL', contents: [toolResult] } } }] : []),
              { entryId, entryType: 'MESSAGE', payload: { message: { role: 'ASSISTANT', contents: [{ type: 'text', text: 'red' }] }, assistantMetadata: { usage } } },
            ],
          },
        }
      }
      throw new Error(`unexpected ${method} ${route}`)
    }
    await getCase('real.tool_read_image.minimax_anthropic').run({
      daemonEnv: 'tool-e2e',
      call: handle,
      request: (route, { method = 'GET', body } = {}) => handle(method, route, body),
      createSpace: async () => spaceId,
      writeArtifact() {},
    })
    return { approved, sessionBody, writtenPngSize }
  }

  const validImageToolResult = {
    type: 'tool_result', toolCallId: 'call_1', toolName: 'read', rendererKey: 'read',
    error: false, detailsJson: '{}',
    contents: [{ type: 'resource', blobId: '00000000-0000-4000-8000-00000000b001', name: 'red.png', totalBytes: null, totalLines: null, preview: null, imageTier: '720P' }],
  }
  const ok = await runWithToolResult(validImageToolResult)
  assert.equal(ok.approved, true)
  assert.ok(ok.writtenPngSize > 0)
  assert.equal(ok.sessionBody.cwd, directory)
  assert.equal(ok.sessionBody.workspaceMode, 'EXISTING')
  assert.equal(ok.sessionBody.contents.length, 1)
  assert.equal(ok.sessionBody.contents[0].type, 'TEXT')
  assert.equal(readdirSync(directory).length, 0)

  await assert.rejects(
    runWithToolResult({ ...validImageToolResult, error: true }),
    /read tool_result/,
  )
  await assert.rejects(
    runWithToolResult({ ...validImageToolResult, contents: [{ type: 'text', text: 'not an image' }] }),
    /image resource/,
  )
})

test('shared branch, stop and task use the UI-selected model when creating their first Agent', async () => {
  const selected = parseUiArgs(['--real-model', 'openai_responses']).realModel
  const { realModel } = parseApiArgs(['--real-model', selected.idSuffix])
  const stopBeforeExecution = new Error('fixture stops at agent creation')
  const modelId = '00000000-0000-4000-8000-000000000001'
  // Only return the selected catalog rows; intercept the first write before any model turn.
  for (const id of sharedRealIds.filter((id) => id !== 'tool.read_turn')) {
    await assert.rejects(getCase(id).run({
      realModel,
      async call(method, route, body) {
        if (method === 'GET' && route === '/api/platform/providers') {
          return { json: [{ name: selected.providerName, providerType: selected.providerType, baseUrl: 'http://fixture.invalid', credential: { configured: true } }] }
        }
        if (method === 'GET' && route === '/api/platform/models') {
          return { json: [{ id: modelId, name: selected.modelName, config: { variants: selected.variants.map((id) => ({ id })) } }] }
        }
        assert.equal(method, 'POST')
        assert.equal(route, '/api/platform/agents')
        assert.equal(body.driver, 'builtin')
        assert.equal(body.defaultModelId, modelId)
        assert.equal(body.variant, selected.variant)
        assert.deepEqual(body.tools, [])
        assert.deepEqual(body.skillIds, [])
        assert.equal(body.useProjectSkills, false)
        assert.ok(Array.isArray(body.subagentIds))
        if (id !== 'real.stop_partial_continue') {
          assert.ok(!Object.hasOwn(body, 'execution'))
          assert.ok(!Object.hasOwn(body, 'config'))
        }
        throw stopBeforeExecution
      },
    }), (error) => error === stopBeforeExecution, id)
  }
})

test('generated docs describe model selection and preserve shared defaults', () => {
  for (const id of sharedRealIds) {
    const { docs } = getCase(id)
    assert.match(docs, /--real-model/)
    assert.match(docs, /未指定时/)
    if (id === 'tool.read_turn' || id === 'real.task_delegation') assert.match(docs, /E2E_BUILTIN_MODEL/)
  }
})
