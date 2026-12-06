import {
  assert,
  assertExactFields,
  cid,
  HttpError,
  sleep,
} from './http.mjs'

/**
 * Harness Runtime 的当前契约辅助函数。
 *
 * 当前端点：
 * - POST /api/harness/threads/{id}/turns：显式 Start / Append
 * - GET  /api/harness/threads/{id}：一致快照（含 stopReceipts）
 * - PUT  /api/harness/threads/{id}/yolo；POST /api/harness/threads/{id}/stop
 * - PUT  /api/harness/threads/{id}/tool-invocations/{toolInvocationId}/approval
 * - GET  /api/harness/builtin/sessions/{sessionId}/entries/{entryId}/provider-request：历史请求预览
 * - WS   /ws/client：明文 Mux events 流承载应用级 Thread/Canvas 事件订阅
 * - GET  /api/platform/environments：只读 Environment 注册表
 * - /api/chat-spaces：ChatSpace、Session 与 Branch 创建；创建请求使用 canonical UUID Idempotency-Key。
 *
 */

function positiveDecimal(value, field) {
  const raw = String(value ?? '')
  assert(/^[1-9]\d*$/.test(raw), `expected positive decimal ${field}: ${JSON.stringify(value)}`)
  return raw
}

/** 实体标识统一为 canonical UUID 字符串（Chat/Thread/Entry/Session/Invocation/Command 均如此）。 */
export function canonicalUuid(value, field) {
  const raw = String(value ?? '')
  assert(
    /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(raw),
    `expected canonical UUID ${field}: ${JSON.stringify(value)}`,
  )
  return raw
}

function nonNegativeDecimal(value, field) {
  const raw = String(value ?? '')
  assert(/^(0|[1-9]\d*)$/.test(raw), `expected non-negative decimal ${field}: ${JSON.stringify(value)}`)
  return raw
}

/**
 * 校验 Thread 投影的不可变执行父关系并返回它：根 Thread 为 null，非根必须是 canonical UUID。
 *
 * <p>{@code parentThreadId} 只表达执行父子归属，不进入 Session 历史；委派产生的子 Thread 必须指回
 * 发起它的父 Thread。断言父关系才能证明「结果来自同一执行树」，同 Session 的另一条线程不会混淆。
 */
export function threadParentIdOf(thread) {
  const parentThreadId = thread?.parentThreadId
  if (parentThreadId !== null) {
    canonicalUuid(parentThreadId, 'parentThreadId')
  }
  return parentThreadId
}

/**
 * 严格校验 Thread 投影的执行根与 YOLO 开关：{@code rootThreadId} 必须是 canonical UUID，
 * {@code yoloEnabled} 必须是显式 boolean（缺失字段绝不兜底为 false）。执行根指向自身且可开启
 * YOLO；子代理指向执行根、自身开关恒为 false。返回校验后的 {@code yoloEnabled}。
 */
export function threadYoloOf(thread, label = 'thread') {
  const threadId = canonicalUuid(thread?.threadId, `${label}.threadId`)
  const parentThreadId = threadParentIdOf(thread)
  const rootThreadId = canonicalUuid(thread?.rootThreadId, `${label}.rootThreadId`)
  assert(
    typeof thread.yoloEnabled === 'boolean',
    `${label}.yoloEnabled must be an explicit boolean: ${JSON.stringify(thread)}`,
  )
  if (parentThreadId === null) {
    assert(
      rootThreadId === threadId,
      `${label}.rootThreadId must point to the root thread itself: ${JSON.stringify(thread)}`,
    )
  } else {
    assert(
      rootThreadId !== threadId,
      `${label}.rootThreadId must point to the execution root, not the child: ${JSON.stringify(thread)}`,
    )
    assert(
      thread.yoloEnabled === false,
      `${label}.yoloEnabled must be false for a child thread: ${JSON.stringify(thread)}`,
    )
  }
  return thread.yoloEnabled
}

/** 校验执行根 Thread 的 YOLO 开关精确等于 {@code enabled}，并强制根自指约束。 */
export function assertRootYoloEnabled(thread, enabled, label = 'thread') {
  assert(typeof enabled === 'boolean', `${label} expected YOLO value must be boolean`)
  assert(
    thread?.parentThreadId === null,
    `${label} must be a root thread: ${JSON.stringify(thread)}`,
  )
  const actual = threadYoloOf(thread, label)
  assert(
    actual === enabled,
    `${label}.yoloEnabled ${actual} != ${enabled}: ${JSON.stringify(thread)}`,
  )
  return actual
}

/** 严格校验 Thread 投影 DTO 的 canonical UUID 标识字段、执行控制与父关系并返回 threadId。 */
export function threadIdOf(thread) {
  const threadId = canonicalUuid(thread?.threadId, 'threadId')
  canonicalUuid(thread.sessionId, 'sessionId')
  canonicalUuid(thread.headEntryId, 'headEntryId')
  threadYoloOf(thread)
  // name 是 Thread 的必需非空展示名称（服务端派生/控制面重命名，绝不回退为 id）。
  assert(
    typeof thread.name === 'string' && thread.name.trim().length > 0,
    `Thread name must be non-blank: ${JSON.stringify(thread)}`,
  )
  assert(
    thread.nextCommandSequence && /^[1-9]\d*$/.test(String(thread.nextCommandSequence)),
    `nextCommandSequence starts at 1: ${JSON.stringify(thread)}`,
  )
  nonNegativeDecimal(thread.version, 'version')
  // 执行控制只有 RUNNABLE / STOPPED；status 只描述本 Thread 自身，二者正交。
  assert(
    thread.executionControl === 'RUNNABLE' || thread.executionControl === 'STOPPED',
    `executionControl must be RUNNABLE|STOPPED: ${JSON.stringify(thread)}`,
  )
  assert(
    THREAD_RUNTIME_STATUSES.has(thread.status),
    `unknown ThreadRuntimeStatus: ${JSON.stringify(thread.status)}`,
  )
  return threadId
}

/** Thread 自身执行活动、退出等待与空闲状态；STOP 与这些状态正交。 */
const THREAD_RUNTIME_STATUSES = new Set(['RUNNING', 'EXIT_PENDING', 'WAITING', 'IDLE'])

/** 由模型名和 variant 构造 Builtin execution。 */
export function builtinExecution(modelName, variant = 'default') {
  assert(modelName, `modelName required: ${modelName}`)
  return {
    driver: 'builtin',
    settings: {
      modelName,
      variant,
    },
  }
}

/** 构造仅包含 Agent 与 Execution 的 BranchSettings；Environment 由 Session 固定。 */
export function branchSettingsOf(agent, executionOrModel) {
  assert(agent?.name, `agent name required: ${JSON.stringify(agent)}`)
  const execution = executionOrModel?.driver
    ? executionOrModel
    : builtinExecution(executionOrModel?.modelName, executionOrModel?.variant)
  assert(execution?.driver && execution?.settings, `execution required: ${JSON.stringify(executionOrModel)}`)
  return { agentName: agent.name, execution }
}

// ---------- 唯一产品写入口 ----------

/** Submit a head-bound Start or an explicitly turn-bound Append and validate its durable receipt. */
export async function submitTurn(ctx, threadId, { idempotencyKey, ...body }) {
  canonicalUuid(threadId, 'threadId')
  canonicalUuid(idempotencyKey, 'idempotencyKey')
  assert(Array.isArray(body.contents) && body.contents.length > 0, 'turn contents must be a non-empty array')
  const append = body.turnId != null
  if (append) {
    canonicalUuid(body.turnId, 'turnId')
    assertExactFields(body, ['turnId', 'contents'], 'Append request')
  } else {
    canonicalUuid(body.expectedHeadEntryId, 'expectedHeadEntryId')
    canonicalUuid(body.agentId, 'agentId')
    assertExactFields(
      body,
      body.modelOverride == null
        ? ['expectedHeadEntryId', 'agentId', 'contents']
        : ['expectedHeadEntryId', 'agentId', 'modelOverride', 'contents'],
      'Start request',
    )
  }
  const path = `/api/harness/threads/${encodeURIComponent(threadId)}/turns`
  const { status, json } = await ctx.request(path, {
    method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey },
    body,
  })
  assert(status === 200, `submit Turn status ${status}: ${JSON.stringify(json)}`)
  assertExactFields(json, ['sessionId', 'threadId', 'turnId', 'commandSequence'], 'Turn receipt')
  canonicalUuid(json.sessionId, 'receipt.sessionId')
  assert(json.threadId === threadId, `receipt threadId ${json.threadId} != ${threadId}`)
  canonicalUuid(json.turnId, 'receipt.turnId')
  positiveDecimal(json.commandSequence, 'receipt.commandSequence')
  return json
}

async function chatSpaceMutation(ctx, method, path, options) {
  let response
  try {
    response = await ctx.request(path, { ...options, method })
  } catch (error) {
    if (!(error instanceof HttpError)) throw error
    throw new Error(`${method} ${path} failed: HTTP ${error.status}: ${error.body}`, { cause: error })
  }
  if (!(response.status >= 200 && response.status < 300)) {
    const body = typeof response.json === 'string' ? response.json : JSON.stringify(response.json)
    throw new Error(`${method} ${path} failed: HTTP ${response.status}: ${body}`)
  }
  return response.json
}

/** Create a ChatSpace; its creator is the owner and needs no separate membership assignment. */
export async function createChatSpace(ctx, { title }) {
  assert(typeof title === 'string' && title.trim(), 'ChatSpace title must be non-blank')
  const space = await chatSpaceMutation(ctx, 'POST', '/api/chat-spaces', { body: { title } })
  canonicalUuid(space.id, 'chatSpace.id')
  assert(space.title === title, `ChatSpace title mismatch: ${JSON.stringify(space)}`)
  return space
}

/** Share the explicit Agent and Environment needed by sessions in this ChatSpace. */
export async function shareChatSpaceAssets(ctx, spaceId, { agentId, environmentId }) {
  canonicalUuid(spaceId, 'spaceId')
  canonicalUuid(agentId, 'agentId')
  canonicalUuid(environmentId, 'environmentId')
  await chatSpaceMutation(ctx, 'PUT', `/api/chat-spaces/${spaceId}/agents/${agentId}`)
  await chatSpaceMutation(ctx, 'PUT', `/api/chat-spaces/${spaceId}/environments/${environmentId}`)
}

/** Create a ChatSpace Session using explicit execution assets and an optional opening turn. */
export async function createChatSpaceSession(ctx, spaceId, {
  idempotencyKey,
  title,
  groupId = null,
  environmentId,
  cwd,
  agentId,
  contents = null,
}) {
  canonicalUuid(spaceId, 'spaceId')
  canonicalUuid(idempotencyKey, 'idempotencyKey')
  if (groupId !== null) canonicalUuid(groupId, 'groupId')
  canonicalUuid(environmentId, 'environmentId')
  canonicalUuid(agentId, 'agentId')
  assert(typeof title === 'string' && title.trim(), 'session title must be non-blank')
  assert(typeof cwd === 'string' && cwd.startsWith('/'), 'cwd must be an absolute path')
  assert(contents === null || (Array.isArray(contents) && contents.length > 0), 'contents must be null or a non-empty array')
  await shareChatSpaceAssets(ctx, spaceId, { agentId, environmentId })
  const created = await chatSpaceMutation(ctx, 'POST', `/api/chat-spaces/${spaceId}/sessions`, {
    headers: { 'Idempotency-Key': idempotencyKey },
    body: { title, groupId, environmentId, cwd, agentId, contents },
  })
  canonicalUuid(created.sessionId, 'created.sessionId')
  canonicalUuid(created.threadId, 'created.threadId')
  if (contents !== null) {
    canonicalUuid(created.initialCommandId, 'created.initialCommandId')
  } else {
    assert(created.initialCommandId == null, `empty session must not have an initial command: ${JSON.stringify(created)}`)
  }
  nonNegativeDecimal(created.treeVersion, 'created.treeVersion')
  return created
}

/** Delete a ChatSpace Session with the current tree version. */
export async function deleteChatSpaceSession(ctx, spaceId, sessionId) {
  canonicalUuid(spaceId, 'spaceId')
  canonicalUuid(sessionId, 'sessionId')
  const tree = (await ctx.call('GET', `/api/chat-spaces/${encodeURIComponent(spaceId)}/tree`)).json
  await ctx.call(
    'DELETE',
    `/api/chat-spaces/${encodeURIComponent(spaceId)}/sessions/${encodeURIComponent(sessionId)}?expectedTreeVersion=${encodeURIComponent(tree.treeVersion)}`,
  )
}

/** Read the flat ChatSpace directory. */
export async function getChatSpaceTree(ctx, spaceId) {
  canonicalUuid(spaceId, 'spaceId')
  const response = await ctx.call('GET', `/api/chat-spaces/${encodeURIComponent(spaceId)}/tree`)
  assert(response.status === 200, `get ChatSpace tree failed: HTTP ${response.status}`)
  const tree = response.json ?? response
  assert(tree && Array.isArray(tree.groups) && Array.isArray(tree.items), `expected flat ChatSpace tree: ${JSON.stringify(tree)}`)
  return tree
}

/** Assert the durable placement of a Session using the ChatSpace directory. */
export async function assertChatSpaceSessionPlacement(ctx, spaceId, sessionId, { environmentId, cwd }) {
  const { items } = await getChatSpaceTree(ctx, spaceId)
  const session = items.find((item) => item.harnessSessionId === sessionId)
  assert(session?.environmentId === environmentId && session.cwd === cwd,
    `Session ${sessionId} placement mismatch: ${JSON.stringify(session)}`)
}

/** Archive a ChatSpace through its versioned member API. */
export async function archiveChatSpace(ctx, spaceId) {
  canonicalUuid(spaceId, 'spaceId')
  const { json: spaces } = await ctx.call('GET', '/api/chat-spaces')
  assert(Array.isArray(spaces), `expected ChatSpace list: ${JSON.stringify(spaces)}`)
  const space = spaces.find((item) => item.id === spaceId)
  assert(space, `ChatSpace ${spaceId} missing from member list`)
  if (space.archivedAt != null) return
  await ctx.call('PUT', `/api/chat-spaces/${spaceId}/archive`, {
    archived: true,
    expectedVersion: space.version,
  })
}

/** Create a branch from a source Thread at exactly one explicit history cut. */
export async function createChatSpaceBranch(ctx, spaceId, sourceThreadId, {
  idempotencyKey,
  title,
  expectedHeadEntryId = null,
  turnEndEntryId = null,
  contents,
  agentId,
}) {
  canonicalUuid(spaceId, 'spaceId')
  canonicalUuid(sourceThreadId, 'sourceThreadId')
  canonicalUuid(idempotencyKey, 'idempotencyKey')
  canonicalUuid(agentId, 'agentId')
  assert((expectedHeadEntryId === null) !== (turnEndEntryId === null), 'exactly one branch cut must be provided')
  if (expectedHeadEntryId !== null) canonicalUuid(expectedHeadEntryId, 'expectedHeadEntryId')
  if (turnEndEntryId !== null) canonicalUuid(turnEndEntryId, 'turnEndEntryId')
  assert(typeof title === 'string' && title.trim(), 'title must be non-blank')
  assert(Array.isArray(contents) && contents.length > 0, 'branch contents must be non-empty')
  const response = await ctx.request(
    `/api/chat-spaces/${encodeURIComponent(spaceId)}/threads/${encodeURIComponent(sourceThreadId)}/branches`,
    { method: 'POST', headers: { 'Idempotency-Key': idempotencyKey }, body: { title, expectedHeadEntryId, turnEndEntryId, contents, agentId } },
  )
  return response.json ?? response
}

/** Fork a completed source turn into a new session through the current H3 endpoint. */
export async function createChatSpaceFork(ctx, spaceId, {
  idempotencyKey, sourceSessionId, sourceThreadId, turnEndEntryId, title, environmentId, cwd,
}) {
  canonicalUuid(spaceId, 'spaceId')
  canonicalUuid(idempotencyKey, 'idempotencyKey')
  canonicalUuid(sourceSessionId, 'sourceSessionId')
  canonicalUuid(sourceThreadId, 'sourceThreadId')
  canonicalUuid(turnEndEntryId, 'turnEndEntryId')
  canonicalUuid(environmentId, 'environmentId')
  assert(typeof title === 'string' && title.trim(), 'title must be non-blank')
  assert(typeof cwd === 'string' && cwd.startsWith('/'), 'cwd must be an absolute path')
  const response = await ctx.request(`/api/chat-spaces/${encodeURIComponent(spaceId)}/forks`, {
    method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey },
    body: { sourceSessionId, sourceThreadId, turnEndEntryId, title, environmentId, cwd },
  })
  return response.json ?? response
}

/**
 * 历史请求预览响应 DTO 的精确 wire 字段集；null 字段由全局 NON_NULL 省略。
 *
 * <p>{@code notice} 是固定能力声明而非噪声；历史预览必须声明它按当前 catalog 与 Provider 配置重建，不是当时的原始字节。
 */
const PREVIEW_FIELDS = [
  'kind',
  'generatedAt',
  'providerType',
  'modelName',
  'bodyByteSize',
  'bodyJson',
  'sourceHeadEntryId',
  'notice',
]

/** 历史预览的固定能力声明（镜像 {@code HarnessProviderRequestPreviewDTO.HISTORICAL_NOTICE}）。 */
export const HISTORICAL_PREVIEW_NOTICE =
  'Preview is reconstructed from the current catalog, provider configuration and model '
  + 'selection against the recorded history before this output. It is not the original '
  + 'request that was sent, and it does not consume uploads or write anything.'

/** 严格校验一份预览响应：精确字段、kind、固定 notice、来源 head 与请求体自洽。 */
export function assertProviderPreview(preview) {
  assert(preview && typeof preview === 'object' && !Array.isArray(preview), JSON.stringify(preview))
  const actual = Object.keys(preview).sort()
  assert(
    actual.length === PREVIEW_FIELDS.length
      && actual.every((field, index) => field === [...PREVIEW_FIELDS].sort()[index]),
    `preview fields must be ${[...PREVIEW_FIELDS].sort().join(',')}, got ${actual.join(',')}`,
  )
  assert(preview.kind === 'HISTORICAL_REQUEST_PREVIEW', `preview kind ${preview.kind} is not historical: ${JSON.stringify(preview)}`)
  assert(
    typeof preview.generatedAt === 'number' && Number.isSafeInteger(preview.generatedAt),
    `preview generatedAt must be an epoch-millisecond integer: ${JSON.stringify(preview.generatedAt)}`,
  )
  assert(
    typeof preview.providerType === 'string' && preview.providerType.trim().length > 0
      && typeof preview.modelName === 'string' && preview.modelName.trim().length > 0,
    `preview must identify the provider/model it was planned for: ${JSON.stringify(preview)}`,
  )
  assert(
    Number.isSafeInteger(preview.bodyByteSize) && preview.bodyByteSize >= 0,
    `preview bodyByteSize must be a non-negative integer: ${JSON.stringify(preview)}`,
  )
  assert(
    typeof preview.bodyJson === 'string' && preview.bodyJson.length > 0,
    `preview bodyJson must be a non-empty string: ${JSON.stringify(preview)}`,
  )
  assert(
    Buffer.byteLength(preview.bodyJson, 'utf8') === preview.bodyByteSize,
    `preview bodyByteSize must be the UTF-8 byte length of the untruncated bodyJson: ${JSON.stringify({
      bodyByteSize: preview.bodyByteSize,
      actual: Buffer.byteLength(preview.bodyJson, 'utf8'),
    })}`,
  )
  canonicalUuid(preview.sourceHeadEntryId, 'preview.sourceHeadEntryId')
  assert(
    preview.notice === HISTORICAL_PREVIEW_NOTICE,
    `preview notice must be the fixed historical capability statement: ${JSON.stringify(preview.notice)}`,
  )
  return preview
}

/**
 * 历史请求预览：GET /api/harness/builtin/sessions/{sessionId}/entries/{entryId}/provider-request。
 *
 * <p>按当前 catalog 与 Provider 配置重建该模型输出之前的请求前缀；响应 MUST 是 HISTORICAL_REQUEST_PREVIEW，
 * 不得冒充当时的原始发送字节。
 */
export async function previewHistoricalRequest(ctx, sessionId, entryId) {
  const id = canonicalUuid(sessionId, 'sessionId')
  const entry = canonicalUuid(entryId, 'entryId')
  const { status, json } = await ctx.call(
    'GET',
    `/api/harness/builtin/sessions/${encodeURIComponent(id)}/entries/${encodeURIComponent(entry)}/provider-request`,
  )
  assert(status === 200, `historical preview status ${status}: ${JSON.stringify(json)}`)
  return assertProviderPreview(json)
}

/**
 * Session Entry 的读取时费用投影：`usageCost` 永远存在（NON_NULL 全局省略只对 null 生效，DTO 声明 ALWAYS），
 * 未计价/非模型输出时为 null，否则是 {@code {currency, amount}} 且 amount 是精确十进制文本（不做展示舍入）。
 * 费用只是查询投影，绝不进入 payload —— 这里同时锁住这两条事实。
 */
export function assertEntryUsageCost(entry) {
  assert(Object.hasOwn(entry, 'usageCost'), `entry must expose usageCost: ${JSON.stringify(entry)}`)
  const cost = entry.usageCost
  if (cost == null) {
    return null
  }
  assert(cost && typeof cost === 'object' && !Array.isArray(cost), JSON.stringify(cost))
  assert(Object.keys(cost).sort().join(',') === 'amount,currency', JSON.stringify(cost))
  assert(typeof cost.currency === 'string' && cost.currency.trim().length > 0, JSON.stringify(cost))
  assert(
    typeof cost.amount === 'string' && /^\d+(\.\d+)?$/.test(cost.amount),
    `usageCost.amount must be a non-negative decimal string (never a number): ${JSON.stringify(cost)}`,
  )
  assert(
    entry.payload != null && typeof entry.payload === 'object' && !Array.isArray(entry.payload)
      && !JSON.stringify(entry.payload).includes('usageCost'),
    `usageCost must not be persisted inside payload: ${JSON.stringify(entry)}`,
  )
  return cost
}

/** 校验一条 Session Entry 的核心只读形状（同一 DTO 同时用于 entries 列表与 Thread snapshot.entries）。 */
export function assertSessionEntry(entry, { sessionId } = {}) {
  canonicalUuid(entry?.entryId, 'entry.entryId')
  canonicalUuid(entry.sessionId, 'entry.sessionId')
  if (sessionId != null) {
    assert(
      String(entry.sessionId) === String(sessionId),
      `entry.sessionId ${entry.sessionId} != requested sessionId ${sessionId}: ${JSON.stringify(entry)}`,
    )
  }
  if (entry.parentEntryId != null) canonicalUuid(entry.parentEntryId, 'entry.parentEntryId')
  assert(typeof entry.entryType === 'string' && entry.entryType, JSON.stringify(entry))
  assert(
    entry.payload != null && typeof entry.payload === 'object' && !Array.isArray(entry.payload),
    JSON.stringify(entry),
  )
  assertEntryUsageCost(entry)
  return entry
}

export async function getThreadSnapshot(ctx, threadId) {
  const { json } = await ctx.call(
    'GET',
    `/api/harness/threads/${encodeURIComponent(threadId)}`,
  )
  const snapshot = json
  assert(snapshot?.thread, `expected Thread snapshot: ${JSON.stringify(json)}`)
  threadIdOf(snapshot.thread)
  return snapshot
}

export async function getThread(ctx, threadId) {
  return (await getThreadSnapshot(ctx, threadId)).thread
}

/** Thread 快照的 root-to-head entries；与 Session Entry Tree 共用同一只读形状（含 usageCost 投影）。 */
export async function snapshotEntries(ctx, threadId) {
  const entries = (await getThreadSnapshot(ctx, threadId)).entries || []
  for (const entry of entries) {
    assertSessionEntry(entry)
  }
  return entries
}

/**
 * 只读 Environment 注册表；Environment UUID id 是 canonical 路由身份，name 是 display name，ready 是统一可用性标记。
 *
 * {@code statusExpiresAt} 是当前状态的只读时间投影（有效连接取 min(lease, lastSeen+heartbeat)）：
 * 无连接或失效时显式为 null，只提示浏览器按权威数据回读一次，不是固定轮询。
 */
export async function listEnvironments(ctx) {
  const { json } = await ctx.call('GET', '/api/platform/environments')
  const environments = json
  assert(Array.isArray(environments), `expected Environment array: ${JSON.stringify(json)}`)
  for (const environment of environments) {
    canonicalUuid(environment.id, 'environment.id')
    assert(
      typeof environment.name === 'string' && environment.name.trim().length > 0,
      `Environment name must be non-empty string: ${JSON.stringify(environment)}`,
    )
    if (environment.daemonVersion != null) {
      assert(
        typeof environment.daemonVersion === 'string' && environment.daemonVersion.trim().length > 0,
        `environment.daemonVersion must be a non-empty string when present: ${JSON.stringify(environment)}`,
      )
    }
    assert(typeof environment.ready === 'boolean', JSON.stringify(environment))
    assert(typeof environment.status === 'string', JSON.stringify(environment))
    assert(Object.hasOwn(environment, 'statusExpiresAt'), 'environment must expose statusExpiresAt')
    const expiresAt = environment.statusExpiresAt
    if (expiresAt != null) {
      assert(
        typeof expiresAt === 'number' && Number.isSafeInteger(expiresAt),
        `statusExpiresAt must be an epoch-millisecond integer: ${JSON.stringify(environment)}`,
      )
      assert(
        environment.status !== 'OFFLINE',
        `OFFLINE environment must not advertise a live statusExpiresAt: ${JSON.stringify(environment)}`,
      )
    }
  }
  return environments
}

/**
 * 更新活动 Turn 的 YOLO 开关，不携带 Thread version。返回权威 Thread DTO。
 */
export async function setThreadYolo(ctx, threadId, { turnId, yoloEnabled }) {
  canonicalUuid(turnId, 'turnId')
  assert(typeof yoloEnabled === 'boolean', 'yoloEnabled must be boolean')
  const { status, json } = await ctx.call(
    'PUT',
    `/api/harness/threads/${encodeURIComponent(threadId)}/yolo`,
    { turnId, yoloEnabled },
  )
  assert(status === 200, `set thread yolo status ${status}: ${JSON.stringify(json)}`)
  const updated = json
  threadIdOf(updated)
  return updated
}

/** 校验一条 StoppedThreadReceiptDTO：身份、边界、计数与仅含 USER_MESSAGE 的 cancelledInputs。 */
function assertStoppedThreadReceipt(receipt) {
  canonicalUuid(receipt?.threadId, 'receipt.threadId')
  canonicalUuid(receipt.stopRequestId, 'receipt.stopRequestId')
  if (receipt.stoppedTurnEndEntryId != null) {
    canonicalUuid(receipt.stoppedTurnEndEntryId, 'receipt.stoppedTurnEndEntryId')
  }
  assert(
    Number.isSafeInteger(receipt.cancelledCommandCount) && receipt.cancelledCommandCount >= 0,
    `cancelledCommandCount must be non-negative integer: ${JSON.stringify(receipt)}`,
  )
  assert(Array.isArray(receipt.cancelledInputs), JSON.stringify(receipt))
  assert(
    receipt.cancelledInputs.length <= receipt.cancelledCommandCount,
    `cancelledInputs must not exceed cancelledCommandCount: ${JSON.stringify(receipt)}`,
  )
  let previous = 0n
  for (const input of receipt.cancelledInputs) {
    assert(/^[1-9]\d*$/.test(String(input?.sequence)), JSON.stringify(input))
    const sequence = BigInt(input.sequence)
    assert(sequence > previous, `cancelledInputs must be ascending: ${JSON.stringify(receipt)}`)
    previous = sequence
    canonicalUuid(input.idempotencyKey, 'cancelledInput.idempotencyKey')
    assert(
      input.type === 'USER_MESSAGE',
      `cancelled input must be USER_MESSAGE: ${JSON.stringify(input)}`,
    )
    assert(
      input.payload != null && typeof input.payload === 'object' && !Array.isArray(input.payload),
      `cancelled input must carry payload: ${JSON.stringify(input)}`,
    )
  }
  return receipt
}

/** 原子 stop（stopRequestId 幂等 replay；version CAS）。返回 {status, thread, stoppedThreads[]}。 */
export async function stopThread(ctx, threadId, { turnId, stopRequestId, expectedVersion }) {
  const targetThreadId = canonicalUuid(threadId, 'threadId')
  canonicalUuid(turnId, 'turnId')
  canonicalUuid(stopRequestId, 'stopRequestId')
  const path = `/api/harness/threads/${targetThreadId}/stop`
  const { status, json } = await ctx.call(
    'POST',
    path,
    {
      turnId,
      stopRequestId,
      expectedVersion: nonNegativeDecimal(expectedVersion, 'expectedVersion'),
    },
  )
  if (status !== 202) throw new HttpError(status, JSON.stringify(json), path)
  const stop = json
  assert(stop?.thread, `expected stop result thread: ${JSON.stringify(json)}`)
  threadIdOf(stop.thread)
  assert(
    stop.status === 'STOPPED' || stop.status === 'REPLAYED',
    `stop status must be STOPPED|REPLAYED: ${JSON.stringify(stop)}`,
  )
  assert(
    Array.isArray(stop.stoppedThreads),
    `stop must return stoppedThreads[] receipts: ${JSON.stringify(stop)}`,
  )
  for (const receipt of stop.stoppedThreads) {
    assertStoppedThreadReceipt(receipt)
  }
  const targetReceipt = stop.stoppedThreads.find((receipt) => receipt.threadId === targetThreadId)
  assert(targetReceipt, `stoppedThreads must contain the target Thread: ${JSON.stringify(stop)}`)
  assert(
    targetReceipt.stopRequestId === stopRequestId,
    `target receipt stopRequestId must equal the request: ${JSON.stringify(stop)}`,
  )
  return stop
}

/**
 * Cleanup 专用 stop：只确保停止已被请求，不等待物理退出。executionControl=STOPPED 表示请求已生效；
 * 否则若仍有本线程活动就发一次 stop。snapshot/version CAS 之间若发生推进，复用同一 stopRequestId
 * 重读最新 version 重试；这只处理 STALE_VERSION，不吞掉其他 HTTP 错误。
 */
export async function stopThreadForCleanup(
  ctx,
  threadId,
  { maxAttempts = 8 } = {},
) {
  assert(threadId && typeof threadId === 'string', 'threadId required')
  const stopRequestId = cid()
  let lastError = null
  for (let attempt = 0; attempt < maxAttempts; attempt += 1) {
    const snapshot = await getThreadSnapshot(ctx, threadId)
    // STOPPED 只表示停止已请求；cleanup 不把请求当作物理退出，也不再重复发 stop。
    if (snapshot.thread.executionControl === 'STOPPED' || snapshot.activeTurnId == null) {
      return
    }
    try {
      await stopThread(ctx, threadId, {
        turnId: snapshot.activeTurnId,
        stopRequestId,
        expectedVersion: snapshot.thread.version,
      })
      return
    } catch (error) {
      if (!(error instanceof HttpError) || error.status !== 409) {
        throw error
      }
      // 只有 Thread version CAS 过期（conflict + STALE_VERSION）可以重读重试，其它冲突原样抛出。
      let problem = null
      try {
        problem = JSON.parse(error.body)
      } catch {
        problem = null
      }
      if (problem?.code !== 'conflict' || problem?.reason !== 'STALE_VERSION') {
        throw error
      }
      lastError = error
    }
  }
  throw lastError || new Error(`thread cleanup stop exhausted: ${threadId}`)
}

/**
 * 决定一次 Tool approval（decisionId 幂等；冲突 decision 409）。返回当前 ToolInvocationDTO。
 * Java 事实：HarnessToolApprovalDTO {turnId, decision: ALLOW|DENY, decisionId, reason}；actor 由服务端从认证主体解析，
 * 请求体绝不允许携带身份字段（携带即未知字段 → 400）。
 * ALLOWED 恢复为 READY 并请求 TOOL Work，DENIED 终止为 FAILED；Thread version touch 一次。
 */
export async function approveToolInvocation(
  ctx,
  threadId,
  toolInvocationId,
  { turnId, decision, decisionId, reason = null },
) {
  const targetTurnId = canonicalUuid(turnId, 'turnId')
  assert(decision === 'ALLOW' || decision === 'DENY', `decision must be ALLOW|DENY: ${decision}`)
  assert(decisionId && typeof decisionId === 'string', 'decisionId required')
  assert(reason == null || typeof reason === 'string', 'reason must be string|null')
  const { status, json } = await ctx.call(
    'PUT',
    `/api/harness/threads/${encodeURIComponent(threadId)}/tool-invocations/${encodeURIComponent(toolInvocationId)}/approval`,
    { turnId: targetTurnId, decision, decisionId, reason },
  )
  assert(status === 200, `approval status ${status}: ${JSON.stringify(json)}`)
  const invocation = json
  assert(invocation?.id && invocation.status, `invalid ToolInvocationDTO: ${JSON.stringify(json)}`)
  canonicalUuid(invocation.id, 'invocation.id')
  return invocation
}

/**
 * 轮询完整快照直到 Thread 真正 quiescent 并返回最终 Thread 投影。
 *
 * 判定基于完整 snapshot 而不是单字段：status=IDLE、queuedCommands 为空、
 * activeAssistantOutput=null、toolInvocations 为空，且同一 cursor/version 必须连续观测两次。
 * executionControl=STOPPED 只表示停止已请求，不能替代活动状态判定。
 * 单次 quiescent 可能落在异步 Work 已移除队列、尚未提交 Thread 尾部状态的瞬时窗口，不能作为
 * 后续 CAS 写入的稳定 cursor。
 */
export async function waitForQuiescentThread(
  ctx,
  threadId,
  { timeoutMs = 30_000, intervalMs = 250 } = {},
) {
  const deadline = Date.now() + timeoutMs
  let last = null
  let quiescentKey = null
  while (Date.now() <= deadline) {
    const snapshot = await getThreadSnapshot(ctx, threadId)
    last = snapshot.thread
    const observation = observeQuiescentSnapshot(quiescentKey, snapshot)
    if (observation.stable) {
      return last
    }
    quiescentKey = observation.key
    await sleep(intervalMs)
  }
  throw new Error(`thread did not become quiescent: ${JSON.stringify(last)}`)
}

/**
 * 将完整快照推进为稳定 quiescent 观测。
 *
 * <p>返回的 key 只在快照当前满足完整 quiescent 条件时存在；stable 仅在前一轮 key 与当前
 * thread/cursor/version 完全一致时为 true。任何 active 状态或 cursor 变化都会清空稳定候选。
 */
export function observeQuiescentSnapshot(previousKey, snapshot) {
  const thread = snapshot?.thread
  assert(
    snapshot && typeof snapshot === 'object' && 'activeAssistantOutput' in snapshot,
    'snapshot must declare activeAssistantOutput',
  )
  if (
    thread?.status !== 'IDLE'
    || (snapshot?.queuedCommands || []).length !== 0
    || snapshot.activeAssistantOutput !== null
    || (snapshot?.toolInvocations || []).length !== 0
  ) {
    return { key: null, stable: false }
  }
  const key = [
    thread.threadId,
    thread.headEntryId,
    thread.nextCommandSequence,
    thread.version,
  ].map(String).join('\u0000')
  return { key, stable: key === previousKey }
}

/**
 * 先建立应用级 Thread 订阅并收到 subscribed ack，再执行 startWork，随后等待当前 Thread
 * 第一条非空模型文本增量。事件通道只提供调用 /stop 的时机，不是 durable 断言来源。
 */
export async function waitForModelTextDeltaAfterEventSubscribed(
  ctx,
  threadId,
  startWork,
  { timeoutMs = 90_000 } = {},
) {
  return waitForModelDeltaAfterEventSubscribed(
    ctx,
    threadId,
    startWork,
    timeoutMs,
    parseModelTextDelta,
    'MODEL_DELTA/TEXT_DELTA',
  )
}

/**
 * 等待第一条非空模型内容增量。模型可能先流出 thinking，再流出 text；stop/partial
 * 契约允许两者进入 durable ASSISTANT_ABORTED，因此取消时机不应绑定到 text。
 */
export async function waitForModelContentDeltaAfterEventSubscribed(
  ctx,
  threadId,
  startWork,
  { timeoutMs = 90_000 } = {},
) {
  return waitForModelDeltaAfterEventSubscribed(
    ctx,
    threadId,
    startWork,
    timeoutMs,
    parseModelContentDelta,
    'MODEL_DELTA/TEXT_DELTA or THINKING_DELTA',
  )
}

async function waitForModelDeltaAfterEventSubscribed(
  ctx,
  threadId,
  startWork,
  timeoutMs,
  parseDelta,
  description,
) {
  const expectedThreadId = canonicalUuid(threadId, 'threadId')
  assert(typeof startWork === 'function', 'startWork must be a function')
  assert(typeof parseDelta === 'function', 'parseDelta must be a function')
  assert(typeof description === 'string' && description, 'description must be non-blank')
  assert(typeof ctx?.openWebSocket === 'function', 'E2E context must expose openWebSocket(path)')
  assert(Number.isFinite(timeoutMs) && timeoutMs > 0, `invalid event timeout: ${timeoutMs}`)

  const deadline = Date.now() + timeoutMs
  const controller = new AbortController()
  const socket = ctx.openWebSocket('/ws/client')
  try {
    await waitForSocketOpen(socket, deadline, controller.signal)
    socket.send(JSON.stringify({
      type: 'subscribe',
      resource: { kind: 'thread', id: expectedThreadId },
    }))
    await waitForApplicationEvent(
      socket,
      deadline,
      controller.signal,
      (frame) => {
        if (
          frame?.type === 'subscribed'
          && sameThreadResource(frame.resource, expectedThreadId)
          && /^(0|[1-9]\d*)$/.test(String(frame.cursor ?? ''))
        ) {
          return { matched: true, value: frame }
        }
        return { matched: false }
      },
      `subscribed ack for thread ${expectedThreadId}`,
    )

    const deltaWait = waitForApplicationEvent(
      socket,
      deadline,
      controller.signal,
      (frame) => {
        if (
          frame?.type === 'event'
          && frame.name === 'realtime'
          && sameThreadResource(frame.resource, expectedThreadId)
        ) {
          const signal = parseDelta(frame.data, expectedThreadId)
          if (signal != null) {
            return { matched: true, value: signal }
          }
        }
        return { matched: false }
      },
      `${description} on thread ${expectedThreadId}`,
    )
    let startResult
    try {
      startResult = await startWork()
    } catch (error) {
      controller.abort()
      await deltaWait.catch(() => undefined)
      throw error
    }
    const signal = await deltaWait
    return { signal, startResult }
  } finally {
    controller.abort()
    try {
      socket.close()
    } catch {
      // Connection may already be closed by the remote endpoint.
    }
  }
}

// ---------- 应用事件 WebSocket 辅助 ----------

function waitForSocketOpen(socket, deadline, signal) {
  return new Promise((resolve, reject) => {
    const cleanup = () => {
      socket.removeEventListener('open', onOpen)
      socket.removeEventListener('error', onError)
      socket.removeEventListener('close', onClose)
      signal.removeEventListener('abort', onAbort)
      clearTimeout(timer)
    }
    const finish = (callback, value) => {
      cleanup()
      callback(value)
    }
    const onOpen = () => finish(resolve)
    const onError = () => finish(reject, new Error('application event WebSocket failed to open'))
    const onClose = (event) => finish(
      reject,
      new Error(`application event WebSocket closed before open: ${event.code}`),
    )
    const onAbort = () => finish(reject, new Error('application event WebSocket open aborted'))
    const timer = setTimeout(
      () => finish(reject, new Error('timed out opening application event WebSocket')),
      remainingMillis(deadline),
    )
    socket.addEventListener('open', onOpen)
    socket.addEventListener('error', onError)
    socket.addEventListener('close', onClose)
    signal.addEventListener('abort', onAbort, { once: true })
  })
}

function waitForApplicationEvent(socket, deadline, signal, matcher, description) {
  return new Promise((resolve, reject) => {
    const cleanup = () => {
      socket.removeEventListener('message', onMessage)
      socket.removeEventListener('error', onError)
      socket.removeEventListener('close', onClose)
      signal.removeEventListener('abort', onAbort)
      clearTimeout(timer)
    }
    const finish = (callback, value) => {
      cleanup()
      callback(value)
    }
    const onMessage = (event) => {
      let frame
      try {
        frame = JSON.parse(String(event.data))
      } catch {
        finish(reject, new Error(`malformed application event frame: ${String(event.data)}`))
        return
      }
      if (frame?.type === 'error') {
        finish(
          reject,
          new Error(`application event error ${frame.code}: ${frame.message}`),
        )
        return
      }
      const result = matcher(frame)
      if (result.matched) {
        finish(resolve, result.value)
      }
    }
    const onError = () => finish(reject, new Error(`application event WebSocket error before ${description}`))
    const onClose = (event) => finish(
      reject,
      new Error(`application event WebSocket closed before ${description}: ${event.code}`),
    )
    const onAbort = () => finish(reject, new Error(`application event wait aborted: ${description}`))
    const timer = setTimeout(
      () => finish(reject, new Error(`timed out waiting for ${description}`)),
      remainingMillis(deadline),
    )
    socket.addEventListener('message', onMessage)
    socket.addEventListener('error', onError)
    socket.addEventListener('close', onClose)
    signal.addEventListener('abort', onAbort, { once: true })
  })
}

function remainingMillis(deadline) {
  return Math.max(1, deadline - Date.now())
}

function sameThreadResource(resource, expectedThreadId) {
  return resource?.kind === 'thread' && resource.id === expectedThreadId
}

function parseModelTextDelta(envelope, expectedThreadId) {
  const signal = parseModelContentDelta(envelope, expectedThreadId)
  if (signal?.kind !== 'TEXT_DELTA') return null
  return {
    threadId: signal.threadId,
    invocationId: signal.invocationId,
    attempt: signal.attempt,
    text: signal.text,
    createdAt: signal.createdAt,
  }
}

function parseModelContentDelta(envelope, expectedThreadId) {
  if (!isRecord(envelope) || !isRecord(envelope.payload)) return null
  if (
    envelope.type !== 'MODEL_DELTA'
    || envelope.subjectKind !== 'MODEL_INVOCATION'
    || envelope.threadId !== expectedThreadId
    || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(
      String(envelope.subjectId || ''),
    )
    || !Number.isSafeInteger(envelope.attempt)
    || envelope.attempt <= 0
    || typeof envelope.createdAt !== 'string'
    || !envelope.createdAt.trim()
    || !Number.isFinite(Date.parse(envelope.createdAt))
    || (envelope.payload.kind !== 'TEXT_DELTA' && envelope.payload.kind !== 'THINKING_DELTA')
    || typeof envelope.payload.text !== 'string'
    || !envelope.payload.text.trim()
  ) {
    return null
  }
  return {
    threadId: envelope.threadId,
    invocationId: envelope.subjectId,
    attempt: envelope.attempt,
    kind: envelope.payload.kind,
    text: envelope.payload.text,
    createdAt: envelope.createdAt,
  }
}

function isRecord(value) {
  return typeof value === 'object' && value != null && !Array.isArray(value)
}
