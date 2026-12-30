/**
 * interaction.pending_input_contract：免费确定性 L1。
 *
 * 用 case 内自建的宿主 127.0.0.1 OpenAI chat-completions SSE mock 让模型的 `ask_user` ToolCall 在 READY 边界被
 * Runtime 冻结为 WAITING_INPUT（不进入审批、不经 Gateway），随后只通过统一人工交互 API 读取待处理列表并提交答案：
 * 问卷原文来自冻结 ToolCall，答案由 Runtime 校验并物化为 ToolResult。全程不调用真实 Provider。
 */
import { createServer } from 'node:http'

import { assert, assertExactFields, cid, expectHttpError, sleep } from '../lib/http.mjs'
import {
  createChatSpaceSession,
  getThreadSnapshot,
  submitTurn,
  waitForQuiescentThread,
} from '../lib/harness.mjs'
import {
  cleanupMockCatalog,
  provisionMockCatalog,
  requireReadyEnvironment,
  sseFrame,
} from '../lib/mock-catalog.mjs'
import { createCaseAdder } from '../lib/registry.mjs'
import { assertEntityId } from '../ui/wire-ids.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)

const UNALLOCATED_ID = '9223372036854775807'

/** 人工等待条目的精确字段集合：Pane 跳转与回答所需的最小事实（判别联合的一个分支）。 */
const INPUT_FIELDS = [
  'type',
  'toolInvocationId',
  'threadId',
  'sessionId',
  'rootThreadId',
  'spaceId',
  'toolCallId',
  'toolName',
  'argumentsJson',
  'createdAt',
]

/** 环境等待条目的精确字段集合：只有聚合身份，没有可操作调用主键。 */
const ENVIRONMENT_WAIT_FIELDS = [
  'type',
  'rootThreadId',
  'spaceId',
  'environmentId',
  'environmentName',
  'waitingCount',
  'createdAt',
]

function interactionIdentity(item) {
  const root = assertEntityId(item.rootThreadId, 'rootThreadId')
  assertEntityId(item.spaceId, 'spaceId')
  switch (item.type) {
    case 'ENVIRONMENT_WAIT':
      assertExactFields(item, ENVIRONMENT_WAIT_FIELDS, 'environment wait')
      return `environment:${root}:${assertEntityId(item.environmentId, 'environmentId')}`
    case 'INPUT':
    case 'APPROVAL':
      if (item.type === 'INPUT') assertExactFields(item, INPUT_FIELDS, 'input')
      return `invocation:${assertEntityId(item.toolInvocationId, 'toolInvocationId')}`
    case 'LOCAL_QUESTION':
    case 'LOCAL_APPROVAL':
      return `local:${assertEntityId(item.interactionId, 'interactionId')}`
    default:
      throw new Error(`unknown interaction type: ${item.type}`)
  }
}

/** InteractionPageDTO 顶层字段；nextCursor 与 freshnessAt 为空时可省略。 */
const INTERACTION_PAGE_FIELDS = ['items', 'nextCursor', 'freshnessAt']

const RECEIPT_FIELDS = [
  'threadId',
  'toolInvocationId',
  'submissionId',
  'actorId',
  'acceptedAt',
  'materialized',
]

/** 服务端 Instant 是 epoch 毫秒整数；小数或负数都不是合法时刻。 */
function assertInstant(value) {
  assert(
    typeof value === 'number' && Number.isInteger(value) && value >= 0,
    `invalid epoch-millisecond instant: ${JSON.stringify(value)}`,
  )
  return value
}

function parseArguments(interaction) {
  assert(typeof interaction.argumentsJson === 'string', JSON.stringify(interaction))
  return JSON.parse(interaction.argumentsJson)
}

function assertInteraction(
  interaction,
  { threadId, rootThreadId, sessionId, spaceId, questionnaire, label },
) {
  assertExactFields(interaction, INPUT_FIELDS, `${label} interaction`)
  assertEntityId(interaction.toolInvocationId, 'toolInvocationId')
  assert(
    interaction.type === 'INPUT'
      && interaction.threadId === threadId
      && interaction.sessionId === sessionId
      // 来源 Thread 保持原始坐标；本 case 只有一条执行根，rootThreadId 必须指向它。
      && interaction.rootThreadId === rootThreadId
      && interaction.spaceId === spaceId
      && interaction.toolName === 'ask_user'
      && typeof interaction.toolCallId === 'string'
      && interaction.toolCallId.trim().length > 0
      && assertInstant(interaction.createdAt) >= 0,
    JSON.stringify(interaction),
  )
  assert(
    JSON.stringify(parseArguments(interaction)) === JSON.stringify(questionnaire),
    `frozen questionnaire must be the assistant ToolCall arguments: ${JSON.stringify(interaction.argumentsJson)}`,
  )
  return interaction
}

/**
 * 以 keyset 游标遍历待处理 Interaction 全集，同时校验分页不变量：页内按 createdAt 升序、跨页主键唯一、
 * 继续翻页必须给出非空游标（服务端只在源耗尽时返回 null）。
 */
export async function collectInteractions(ctx, { pageSize = 100, maxPages = 20, rootThreadId = null } = {}) {
  const items = []
  const seen = new Set()
  let cursor = ''
  let previousCreatedAt = null
  for (let page = 0; page < maxPages; page++) {
    const filter = rootThreadId ? `&rootThreadId=${encodeURIComponent(rootThreadId)}` : ''
    const query = `?limit=${pageSize}${filter}${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`
    const page$ = (await ctx.call('GET', `/api/harness/interactions${query}`)).json
    // nextCursor 与 freshnessAt 是可空的可选字段：NON_NULL 序列化在空值时省略，按「省略即 null」归一后再做精确字段校验。
    assertExactFields(
      { nextCursor: null, freshnessAt: null, ...page$ },
      INTERACTION_PAGE_FIELDS,
      'interaction page',
    )
    // freshnessAt 是可选的服务端权威回读时刻：省略表示没有时间驱动的变更。
    if (page$.freshnessAt != null) {
      assertInstant(page$.freshnessAt)
    }
    assert(Array.isArray(page$.items), JSON.stringify(page$))
    assert(page$.items.length <= pageSize, JSON.stringify(page$))
    for (const interaction of page$.items) {
      const identity = interactionIdentity(interaction)
      assert(!seen.has(identity), `duplicate interaction across pages: ${identity}`)
      seen.add(identity)
      const createdAt = assertInstant(interaction.createdAt)
      assert(previousCreatedAt == null || previousCreatedAt <= createdAt,
        `interactions must be ordered by createdAt: ${JSON.stringify(interaction)}`)
      previousCreatedAt = createdAt
      items.push(interaction)
    }
    // The server looks ahead one visible item: a full page can still be the last page.
    if (page$.nextCursor == null) return items
    assert(page$.items.length === pageSize, 'interaction page with nextCursor must be full')
    assert(typeof page$.nextCursor === 'string' && page$.nextCursor.trim(), JSON.stringify(page$))
    cursor = page$.nextCursor
  }
  throw new Error(`interaction paging did not terminate within ${maxPages} pages`)
}

async function waitForPendingInteraction(ctx, { threadId, timeoutMs = 60_000 }) {
  const deadline = Date.now() + timeoutMs
  let last = null
  while (Date.now() <= deadline) {
    const items = await collectInteractions(ctx)
    last = items
    const found = items.find((interaction) => interaction.threadId === threadId)
    if (found) {
      return found
    }
    await sleep(200)
  }
  throw new Error(`pending interaction never appeared for thread ${threadId}: ${JSON.stringify(last)}`)
}

async function waitForInteractionGone(ctx, toolInvocationId, { timeoutMs = 30_000 } = {}) {
  const deadline = Date.now() + timeoutMs
  let last = null
  while (Date.now() <= deadline) {
    last = await collectInteractions(ctx)
    if (!last.some((interaction) => interaction.toolInvocationId === toolInvocationId)) {
      return
    }
    await sleep(200)
  }
  throw new Error(`interaction ${toolInvocationId} stayed pending: ${JSON.stringify(last)}`)
}

registerCase({
  id: 'interaction.pending_input_contract',
  level: 'L1',
  // 本 case 把 Provider baseUrl 指向 case 内自建的宿主 127.0.0.1 mock；distributed 容器内无法回连宿主 loopback。
  requires: ['host-mock', 'tools'],
  title: '统一人工交互 API：ask_user 待处理列表、答案物化与门禁',
  docs: '本地 OpenAI SSE mock 触发内置 ask_user（Runtime 按工具名冻结为 WAITING_INPUT，不进审批）；ChatSpace session 的 cwd 校验仍要求一个 READY Environment/Daemon：GET /api/harness/interactions 按当前用户可见的 ChatSpace 归属返回 (createdAt, invocation) 升序 keyset 分页（limit 默认 50、[1,100]、非法参数 400），页只含当前页 items、游标 nextCursor 与可省略的权威回读时刻 freshnessAt（本 case 无环境 Tool 等待时省略）；可选 rootThreadId 按执行根过滤（返回该根及其后代，响应项保留来源 threadId/sessionId 并给出 rootThreadId；不存在的根 404、非法 canonical 400），非法 rootThreadId 返回 400；INPUT 条目是判别联合分支，只携带冻结问卷原文、数字 ID 调用坐标与归属（没有审批或环境聚合字段）；满页也可以是末页，条目携带所属 ChatSpace 的 spaceId；POST /api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/input 的 ANSWER 请求携带活动 controlId 和与路径 invocation 相等的 questionId，DECLINE 只携带 controlId（未知字段、缺失必填字段、未知判别、拒答携带答案 400；答案不满足冻结问卷 409；未知目标 409），接受后同 submissionId 精确重放 materialized=true，换 submissionId 409；回答物化为 ToolResult 后交互消失、Thread 以答案收敛',
  async run(ctx) {
    const suffix = cid().slice(0, 8)
    const marker = `INTERACTION-PENDING-${suffix}`
    const questionnaire = {
      questions: [
        {
          question: 'Which resolution should the export use?',
          options: [
            { label: '720P', description: 'Faster download' },
            { label: '1080P', recommended: true },
          ],
        },
      ],
    }
    const chosenAnswer = '1080P'
    const finalText = `E2E_INTERACTION_ANSWERED ${suffix}`
    const title = `interaction-pending-${suffix}`
    const mock = new AskUserMock({ marker, questionnaire, finalText })

    const catalog = {}
    let space = null
    let sessionId = null
    let threadId = null
    let activeControlId = null
    let primaryError = null
    try {
      const environment = await requireReadyEnvironment(ctx)
      await provisionMockCatalog(ctx, catalog, mock, {
        name: `interaction-${suffix}`,
        systemPrompt: 'Ask the user with ask_user, then report the accepted answer.',
        // ask_user 是内置 SELECTABLE 工具：只有显式声明的 Agent 才把问卷工具暴露给模型。
        tools: ['ask_user'],
        outputLimit: 256,
      })
      space = { id: await ctx.createSpace(title), title }

      // 分页参数边界：limit 必须落在 [1,100]，cursor 必须是服务端给出的 keyset。
      for (const query of ['?limit=0', '?limit=101', '?limit=abc', '?cursor=not-a-cursor']) {
        await expectHttpError(() => ctx.call('GET', `/api/harness/interactions${query}`), {
          status: 400,
          code: 'validation',
        })
      }

      const created = await createChatSpaceSession(ctx, space.id, {
        idempotencyKey: cid(),
        title,
        environmentId: environment.id,
        cwd: environment.homeDirectory,
        agentId: catalog.agent.id,
      })
      sessionId = created.sessionId
      threadId = created.threadId
      const emptyThread = await getThreadSnapshot(ctx, threadId)
      const startReceipt = await submitTurn(ctx, threadId, {
        idempotencyKey: cid(),
        expectedHeadEntryId: emptyThread.thread.headEntryId,
        agentId: catalog.agent.id,
        contents: [{ type: 'TEXT', text: marker }],
      })
      activeControlId = assertEntityId(startReceipt.controlId, 'controlId')
      assert(
        startReceipt.threadId === threadId && startReceipt.sessionId === sessionId,
        `interaction Start receipt: ${JSON.stringify(startReceipt)}`,
      )

      const pending = assertInteraction(
        await waitForPendingInteraction(ctx, { threadId }),
        {
          threadId,
          rootThreadId: threadId,
          sessionId,
          spaceId: space.id,
          questionnaire,
          label: 'pending',
        },
      )
      assert(
        mock.requests.some((request) => request.outcome === 'tool-call'),
        `mock did not emit the ask_user ToolCall: ${JSON.stringify(mock.requests)}`,
      )

      // rootThreadId 过滤：按执行根返回该根（含后代）的待办，响应项仍保留来源 threadId/sessionId。
      const filtered = (
          await ctx.call(
            'GET',
            `/api/harness/interactions?limit=1&rootThreadId=${encodeURIComponent(threadId)}`,
          )
        ).json
      assertExactFields(
        { nextCursor: null, freshnessAt: null, ...filtered },
        INTERACTION_PAGE_FIELDS,
        'root-filtered interaction page',
      )
      // 本 case 的等待全部来自本地 ask_user，没有任何 Environment Tool 等待，因此不存在时间驱动的环境等待变更时刻。
      assert(filtered.freshnessAt == null, JSON.stringify(filtered.freshnessAt))
      assert(
        filtered.items.length === 1
          && filtered.items[0].toolInvocationId === pending.toolInvocationId
          && filtered.items[0].threadId === threadId
          && filtered.items[0].rootThreadId === threadId
          && filtered.nextCursor == null,
        `root filter must return exactly the pending interaction of that root: ${JSON.stringify(filtered)}`,
      )
      // 过滤器身份必须是已存在的执行根：不存在的 Thread 404，非法 canonical 与非根 400。
      await expectHttpError(
        () => ctx.call('GET', `/api/harness/interactions?rootThreadId=${UNALLOCATED_ID}`),
        { status: 404, code: 'not_found' },
      )
      await expectHttpError(
        () => ctx.call('GET', '/api/harness/interactions?rootThreadId=01'),
        { status: 400, code: 'validation' },
      )
      // 过滤器只缩小可见集，不改变未过滤视图：无过滤时仍能看到该待办。
      assert(
        (await collectInteractions(ctx)).some(
          (interaction) => interaction.toolInvocationId === pending.toolInvocationId,
        ),
        'unfiltered view must still expose the pending interaction',
      )

      // 提交请求形状严格校验：答案/拒答联合缺失判别、未知字段、拒答携带答案都在触达领域前 400。
      const submissionId = cid()
      const controlId = activeControlId
      const inputPath =
        `/api/harness/threads/${threadId}/tool-invocations/${pending.toolInvocationId}/input`
      for (const body of [
        { submissionId, controlId, questionId: pending.toolInvocationId, answers: [[chosenAnswer]] },
        { type: 'ANSWER', submissionId, controlId, questionId: pending.toolInvocationId, answers: [[chosenAnswer]], actor: 'forged' },
        { type: 'ANSWER', submissionId, controlId, questionId: pending.toolInvocationId, answers: [[chosenAnswer]], actorId: UNALLOCATED_ID },
        { type: 'DECLINE', submissionId, controlId, answers: [[chosenAnswer]] },
        { type: 'ANSWER', submissionId, controlId, questionId: pending.toolInvocationId },
        { type: 'ANSWER', submissionId: 'not-a-uuid', controlId, questionId: pending.toolInvocationId, answers: [[chosenAnswer]] },
      ]) {
        await expectHttpError(() => ctx.call('POST', inputPath, body), { status: 400, code: 'validation' })
      }
      // 未知目标与不满足冻结问卷的答案由 Runtime 判定 409，且不写入任何事实。
      const unknownToolInvocationId = UNALLOCATED_ID
      await expectHttpError(
        () =>
          ctx.call(
            'POST',
            `/api/harness/threads/${threadId}/tool-invocations/${unknownToolInvocationId}/input`,
            {
              type: 'ANSWER',
              submissionId: cid(),
              controlId,
              questionId: unknownToolInvocationId,
              answers: [[chosenAnswer]],
            },
          ),
        { status: 409, code: 'conflict', reason: 'INPUT_SUBMISSION_NOT_APPLICABLE' },
      )
      await expectHttpError(
        () =>
          ctx.call('POST', inputPath, {
            type: 'ANSWER',
            submissionId: cid(),
            controlId,
            questionId: pending.toolInvocationId,
            answers: [['720P', '1080P']],
          }),
        { status: 409, code: 'conflict', reason: 'INPUT_SUBMISSION_INVALID' },
      )
      const stillPending = await waitForPendingInteraction(ctx, { threadId })
      assert(
        stillPending.toolInvocationId === pending.toolInvocationId,
        JSON.stringify(stillPending),
      )

      // 接受答案：回执只报告服务端事实，操作者身份来自部署边界。
      const actor = (await ctx.call('GET', '/api/auth/me')).json
      assertEntityId(actor?.id, 'authenticated actor id')
      const accepted = await ctx.call('POST', inputPath, {
        type: 'ANSWER',
        submissionId,
        controlId,
        questionId: pending.toolInvocationId,
        answers: [[chosenAnswer]],
      })
      assert(accepted.status === 200, `submit input status ${accepted.status}`)
      const receipt = accepted.json
      assertExactFields(receipt, RECEIPT_FIELDS, 'input receipt')
      assert(
        receipt.threadId === threadId
          && receipt.toolInvocationId === pending.toolInvocationId
          && receipt.submissionId === submissionId
          && receipt.actorId === actor.id
          && assertInstant(receipt.acceptedAt) >= 0
          && receipt.materialized === false,
        JSON.stringify(receipt),
      )

      // 回答先物化为 ToolResult，再检查已物化事实的同 submissionId 精确重放。
      // 立即重放可能仍处于 accepted-but-not-materialized，不用时序猜测代替门禁。
      await waitForInteractionGone(ctx, pending.toolInvocationId)
      // 接受答案即移出待办；必须等 Thread 收敛，才可断言 ToolResult 已持久化。
      await waitForQuiescentThread(ctx, threadId, {
        timeoutMs: 60_000,
        intervalMs: 200,
      })
      const replayed = (
          await ctx.call('POST', inputPath, {
            type: 'ANSWER',
            submissionId,
            controlId,
            questionId: pending.toolInvocationId,
            answers: [[chosenAnswer]],
          })
        ).json
      assertExactFields(replayed, RECEIPT_FIELDS, 'replayed receipt')
      assert(
        replayed.submissionId === submissionId
          && replayed.threadId === threadId
          && replayed.toolInvocationId === pending.toolInvocationId
          && replayed.actorId === actor.id
          && replayed.acceptedAt === receipt.acceptedAt
          && replayed.materialized === true,
        JSON.stringify(replayed),
      )
      // 另一个提交身份不得改写已接受事实。
      await expectHttpError(
        () =>
          ctx.call('POST', inputPath, {
            type: 'ANSWER',
            submissionId: cid(),
            controlId,
            questionId: pending.toolInvocationId,
            answers: [[chosenAnswer]],
          }),
        { status: 409, code: 'conflict', reason: 'INPUT_SUBMISSION_MISMATCH' },
      )

      // 回答物化后 Thread 以 ToolResult 收敛到终态。
      const thread = await waitForQuiescentThread(ctx, threadId, {
        timeoutMs: 60_000,
        intervalMs: 200,
      })
      assert(thread.status === 'IDLE', JSON.stringify(thread))
      const snapshot = await getThreadSnapshot(ctx, threadId)
      const entries = snapshot.entries || []
      const resultEntry = entries.find((entry) => {
        if (String(entry?.entryType || '').toUpperCase() !== 'MESSAGE') {
          return false
        }
        const payload = entry.payload ?? {}
        return payload.message?.role === 'TOOL'
          && payload.toolResultMetadata?.invocationId === pending.toolInvocationId
          && payload.message.contents.some((content) => content.type === 'tool_result'
            && content.toolCallId === pending.toolCallId && content.error === false)
      })
      assert(
        resultEntry,
        `materialized ToolResult for ${pending.toolInvocationId} not found: ${JSON.stringify(entries.map((entry) => entry.entryType))}`,
      )
      // 历史请求预览：以真实模型输出为锚点复现「该输出之前的请求前缀」，必须恒为只读。
      const assistantOutput = entries
        .filter((entry) => String(entry?.entryType || '').toUpperCase() === 'MESSAGE')
        .map((entry) => ({ entry, payload: entry.payload ?? {} }))
        .find(({ payload }) => payload?.message?.role === 'ASSISTANT' && payload?.assistantMetadata)
      assert(
        assistantOutput,
        `expected a durable assistant model output: ${JSON.stringify(entries.map((entry) => entry.entryType))}`,
      )
      const previewResponse = await ctx.call(
        'GET',
        `/api/harness/builtin/sessions/${encodeURIComponent(sessionId)}/entries/${encodeURIComponent(String(assistantOutput.entry.entryId))}/provider-request`,
      )
      assert(previewResponse.status === 200, `historical preview status ${previewResponse.status}`)
      const historical = previewResponse.json
      assertExactFields(
        historical,
        ['recordedAt', 'modelName', 'sourceHeadEntryId', 'messages'],
        'historical provider preview',
      )
      assert(typeof historical.recordedAt === 'number' && Number.isSafeInteger(historical.recordedAt) && historical.recordedAt >= 0, JSON.stringify(historical))
      assert(typeof historical.modelName === 'string' && historical.modelName.trim().length > 0, JSON.stringify(historical))
      assert(
        historical.sourceHeadEntryId === String(assistantOutput.entry.parentEntryId),
        `historical preview prefix head must be the output parent: ${JSON.stringify(historical)}`,
      )
      assert(Array.isArray(historical.messages) && historical.messages.length === 1, JSON.stringify(historical))
      assertExactFields(historical.messages[0], ['role', 'contentCount'], 'historical preview message')
      assert(
        historical.messages[0].role === 'USER' && historical.messages[0].contentCount === 1,
        JSON.stringify(historical),
      )
      // 历史预览是只读面：不写 Entry、不推进 cursor。
      assert(
        JSON.stringify((await getThreadSnapshot(ctx, threadId)).entries) === JSON.stringify(entries),
        'historical preview must not write any Entry',
      )

      const finalRequest = mock.requests.filter((request) => request.outcome === 'final').at(-1)
      assert(
        finalRequest && JSON.stringify(finalRequest.body.messages).includes(chosenAnswer),
        `accepted answer must be delivered to the Provider: ${JSON.stringify(mock.requests)}`,
      )
      assert(
        JSON.stringify(entries).includes(finalText),
        `final assistant text not durable: ${JSON.stringify(entries.length)}`,
      )
      ctx.writeArtifact(
        'interaction-pending-input.json',
        JSON.stringify({ pending, receipt, replayed, entries, providerRequests: mock.requests }, null, 2),
      )
    } catch (error) {
      primaryError = error
    } finally {
      const cleanupError = await cleanupMockCatalog(ctx, catalog, {
        spaceId: space?.id,
        sessionId,
        threadId,
      })
      primaryError ??= mock.failure ?? cleanupError
    }
    if (primaryError != null) throw primaryError
  },
})

/** 只在本 case 生命周期内监听 127.0.0.1 的 OpenAI chat-completions SSE mock：先回 ask_user ToolCall，再回终态文本。 */
export class AskUserMock {
  constructor({ marker, questionnaire, finalText }) {
    this.marker = marker
    this.questionnaire = questionnaire
    this.finalText = finalText
    this.requests = []
    this.sockets = new Set()
    this.server = createServer((request, response) => {
      this.handle(request, response).catch((cause) => {
        this.failure ??= new Error('ask_user mock request failed', { cause })
        if (response.destroyed) return
        if (response.headersSent) response.destroy()
        else response.writeHead(400, { Connection: 'close' }).end()
      })
    })
    this.server.on('connection', (socket) => {
      this.sockets.add(socket)
      socket.once('close', () => this.sockets.delete(socket))
    })
    this.listening = false
    this.base = null
    this.toolCallSent = false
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

  async handle(request, response) {
    if (request.method !== 'POST' || request.url !== '/v1/chat/completions') {
      response.writeHead(request.method === 'POST' ? 404 : 405, { Connection: 'close' })
      response.end()
      return
    }
    const body = JSON.parse(await readRequestBody(request))
    const messages = JSON.stringify(body.messages || [])
    const record = { index: this.requests.length + 1, body, outcome: null }
    this.requests.push(record)
    if (!messages.includes(this.marker)) {
      record.outcome = 'unexpected-request'
      response.writeHead(400, { 'Content-Type': 'application/json' })
      response.end(JSON.stringify({ error: { message: 'expected E2E marker in messages' } }))
      return
    }
    if (!this.toolCallSent) {
      this.toolCallSent = true
      record.outcome = 'tool-call'
      this.sendToolCall(response, body, record.index)
      return
    }
    record.outcome = 'final'
    this.sendText(response, body, this.finalText, record.index)
  }

  sendToolCall(response, body, requestIndex) {
    response.writeHead(200, {
      'Content-Type': 'text/event-stream',
      'Cache-Control': 'no-cache',
      Connection: 'keep-alive',
    })
    response.write(
      sseFrame({
        id: `e2e-ask-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        choices: [
          {
            index: 0,
            delta: {
              role: 'assistant',
              tool_calls: [
                {
                  index: 0,
                  id: `call_${requestIndex}`,
                  type: 'function',
                  function: {
                    name: 'ask_user',
                    arguments: JSON.stringify(this.questionnaire),
                  },
                },
              ],
            },
            finish_reason: null,
          },
        ],
      }),
    )
    response.write(
      sseFrame({
        id: `e2e-ask-final-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        choices: [{ index: 0, delta: {}, finish_reason: 'tool_calls' }],
      }),
    )
    response.write(
      sseFrame({
        id: `e2e-ask-usage-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        usage: {
          prompt_tokens: 10,
          completion_tokens: 5,
          total_tokens: 15,
        },
      }),
    )
    response.end('data: [DONE]\n\n')
  }

  sendText(response, body, text, requestIndex) {
    response.writeHead(200, {
      'Content-Type': 'text/event-stream',
      'Cache-Control': 'no-cache',
      Connection: 'keep-alive',
    })
    response.write(
      sseFrame({
        id: `e2e-answer-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        choices: [{ index: 0, delta: { role: 'assistant', content: text }, finish_reason: null }],
      }),
    )
    response.write(
      sseFrame({
        id: `e2e-answer-final-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        choices: [{ index: 0, delta: {}, finish_reason: 'stop' }],
      }),
    )
    response.write(
      sseFrame({
        id: `e2e-answer-usage-${requestIndex}`,
        object: 'chat.completion.chunk',
        created: Math.floor(Date.now() / 1000),
        model: body.model || 'e2e-model',
        usage: {
          prompt_tokens: 10,
          completion_tokens: 5,
          total_tokens: 15,
        },
      }),
    )
    response.end('data: [DONE]\n\n')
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
