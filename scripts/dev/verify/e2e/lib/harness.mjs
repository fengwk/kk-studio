import {
  assert,
  assertDecimalVersion,
  assertExactFields,
  canonicalId,
  cid,
  HttpError,
  isCanonicalId,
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
 * - WS   /ws/client：明文 Mux events 流承载应用级 Thread 事件订阅
 * - GET  /api/platform/environments：只读 Environment 注册表
 * - /api/chat-spaces：ChatSpace、Session 与 Branch 创建；创建请求使用 canonical UUID Idempotency-Key。
 *
 */

/** UUID 请求键、确认令牌与文件读取凭据不是业务实体 ID。 */
export function canonicalUuid(value, field) {
  assert(
    typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value),
    `expected canonical UUID ${field}`,
  )
  return value
}

function assertInputContents(contents) {
  assert(Array.isArray(contents) && contents.length > 0, 'contents must be a non-empty array')
  for (const content of contents) {
    if (content?.type === 'TEMP_ATTACHMENT') canonicalId(content.receiptId, 'receiptId')
    if (content?.type === 'ATTACHMENT') canonicalId(content.uploadId, 'uploadId')
    if (content?.type === 'RESOURCE') canonicalUuid(content.fileToken, 'fileToken')
  }
}

/**
 * 校验 Thread 投影的不可变执行父关系并返回它：根 Thread 为 null，非根必须是规范正十进制字符串。
 *
 * <p>{@code parentThreadId} 只表达执行父子归属，不进入 Session 历史；委派产生的子 Thread 必须指回
 * 发起它的父 Thread。断言父关系才能证明「结果来自同一执行树」，同 Session 的另一条线程不会混淆。
 */
export function threadParentIdOf(thread) {
  const parentThreadId = thread?.parentThreadId
  if (parentThreadId !== null) {
    canonicalId(parentThreadId, 'parentThreadId')
  }
  return parentThreadId
}

/**
 * 严格校验 Thread 投影的执行根与 YOLO 开关：{@code rootThreadId} 必须是规范正十进制字符串，
 * {@code yoloEnabled} 必须是显式 boolean（缺失字段绝不兜底为 false）。执行根指向自身且可开启
 * YOLO；子代理指向执行根、自身开关恒为 false。返回校验后的 {@code yoloEnabled}。
 */
export function threadYoloOf(thread, label = 'thread') {
  const threadId = canonicalId(thread?.threadId, `${label}.threadId`)
  const parentThreadId = threadParentIdOf(thread)
  const rootThreadId = canonicalId(thread?.rootThreadId, `${label}.rootThreadId`)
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

/** 严格校验 Thread 投影 DTO 的数字标识字段、执行控制与父关系并返回 threadId。 */
export function threadIdOf(thread) {
  const threadId = canonicalId(thread?.threadId, 'threadId')
  canonicalId(thread.sessionId, 'sessionId')
  canonicalId(thread.headEntryId, 'headEntryId')
  threadYoloOf(thread)
  // name 是 Thread 的必需非空展示名称（服务端派生/控制面重命名，绝不回退为 id）。
  assert(
    typeof thread.name === 'string' && thread.name.trim().length > 0,
    `Thread name must be non-blank: ${JSON.stringify(thread)}`,
  )
  assertDecimalVersion(thread.version)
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

// ---------- 唯一产品写入口 ----------

/** Submit a head-bound Start or a controlId-bound Append to /turns and validate its durable receipt. */
export async function submitTurn(ctx, threadId, { idempotencyKey, ...body }) {
  canonicalId(threadId, 'threadId')
  canonicalUuid(idempotencyKey, 'idempotencyKey')
  assertInputContents(body.contents)
  assert(!Object.hasOwn(body, 'turnId'), 'Legacy turnId append target is not accepted; use controlId')
  const append = body.controlId != null
  if (append) {
    canonicalId(body.controlId, 'controlId')
    assertExactFields(body, ['controlId', 'contents'], 'Append request')
  } else {
    canonicalId(body.expectedHeadEntryId, 'expectedHeadEntryId')
    canonicalId(body.agentId, 'agentId')
    if (body.modelOverride?.type === 'BUILTIN') canonicalId(body.modelOverride.modelId, 'modelOverride.modelId')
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
  assertExactFields(json, ['sessionId', 'threadId', 'controlId', 'commandSequence'], 'Turn receipt')
  canonicalId(json.sessionId, 'receipt.sessionId')
  assert(json.threadId === threadId, `receipt threadId ${json.threadId} != ${threadId}`)
  canonicalId(json.controlId, 'receipt.controlId')
  canonicalId(json.commandSequence, 'receipt.commandSequence')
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
  canonicalId(space.id, 'chatSpace.id')
  assert(space.title === title, `ChatSpace title mismatch: ${JSON.stringify(space)}`)
  return space
}

/** Share the explicit Agent and Environment needed by sessions in this ChatSpace. */
export async function shareChatSpaceAssets(ctx, spaceId, { agentId, environmentId }) {
  canonicalId(spaceId, 'spaceId')
  canonicalId(agentId, 'agentId')
  canonicalId(environmentId, 'environmentId')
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
  canonicalId(spaceId, 'spaceId')
  canonicalUuid(idempotencyKey, 'idempotencyKey')
  if (groupId !== null) canonicalId(groupId, 'groupId')
  canonicalId(environmentId, 'environmentId')
  canonicalId(agentId, 'agentId')
  assert(typeof title === 'string' && title.trim(), 'session title must be non-blank')
  assert(typeof cwd === 'string' && cwd.startsWith('/'), 'cwd must be an absolute path')
  if (contents !== null) assertInputContents(contents)
  await shareChatSpaceAssets(ctx, spaceId, { agentId, environmentId })
  const created = await chatSpaceMutation(ctx, 'POST', `/api/chat-spaces/${spaceId}/sessions`, {
    headers: { 'Idempotency-Key': idempotencyKey },
    body: { title, groupId, environmentId, workspaceMode: 'EXISTING', cwd, agentId, contents },
  })
  assertExactFields(created, ['sessionId', 'threadId'], 'Session creation receipt')
  canonicalId(created.sessionId, 'created.sessionId')
  canonicalId(created.threadId, 'created.threadId')
  return created
}

/** Remove a case-owned Session from its current group, then confirm its permanent deletion as owner. */
export async function deleteChatSpaceSession(ctx, spaceId, sessionId) {
  canonicalId(spaceId, 'spaceId')
  canonicalId(sessionId, 'sessionId')
  const { sessions } = await getChatSpaceTree(ctx, spaceId)
  const session = sessions.find(({ id }) => id === sessionId)
  assert(session, `Session ${sessionId} missing from ChatSpace tree`)
  // Root groupId may be omitted by the server's NON_NULL JSON policy.
  const expectedGroupId = session.groupId == null ? 'root' : canonicalId(session.groupId, 'session.groupId')
  const spacePath = `/api/chat-spaces/${spaceId}`
  const removed = await ctx.call('DELETE', `${spacePath}/sessions/${sessionId}?expectedGroupId=${expectedGroupId}`)
  assert(removed.status === 204, `remove session failed: HTTP ${removed.status}: ${JSON.stringify(removed.json)}`)

  const trashPath = `${spacePath}/trash/${sessionId}`
  const { status, json: preview } = await ctx.call('POST', `${trashPath}/delete-confirmation`)
  assert(status === 200, `prepare trash delete failed: HTTP ${status}`)
  const confirmation = canonicalUuid(preview?.confirmation, 'trash confirmation')
  const deleted = await ctx.request(trashPath, {
    method: 'DELETE',
    headers: { 'Trash-Confirmation': confirmation },
  })
  assert(deleted.status === 204, `delete trash session failed: HTTP ${deleted.status}`)
}

/** Read the flat ChatSpace directory. */
export async function getChatSpaceTree(ctx, spaceId) {
  canonicalId(spaceId, 'spaceId')
  const response = await ctx.call('GET', `/api/chat-spaces/${encodeURIComponent(spaceId)}/tree`)
  assert(response.status === 200, `get ChatSpace tree failed: HTTP ${response.status}`)
  const tree = response.json
  assertExactFields(tree, ['groups', 'sessions'], 'ChatSpace tree')
  assert(Array.isArray(tree.groups) && Array.isArray(tree.sessions), `expected flat ChatSpace tree: ${JSON.stringify(tree)}`)
  return tree
}

/** Assert the durable placement of a Session using the ChatSpace directory. */
export async function assertChatSpaceSessionPlacement(ctx, spaceId, sessionId, { environmentId, cwd }) {
  const { sessions } = await getChatSpaceTree(ctx, spaceId)
  const session = sessions.find(({ id }) => id === sessionId)
  assert(
    session?.environmentId === environmentId
      && session.workspaceMode === 'EXISTING'
      && session.cwd === cwd
      && Array.isArray(session.threads)
      && session.threads.length > 0
      && session.threads.every((thread) => thread?.cwd === cwd),
    `Session ${sessionId} EXISTING placement mismatch: ${JSON.stringify(session)}`,
  )
}

/** Archive a ChatSpace through its versioned member API. */
export async function archiveChatSpace(ctx, spaceId) {
  canonicalId(spaceId, 'spaceId')
  const { status, json: spaces } = await ctx.call('GET', '/api/chat-spaces')
  assert(status === 200 && Array.isArray(spaces), `expected ChatSpace list: HTTP ${status} ${JSON.stringify(spaces)}`)
  const space = spaces.find((item) => item.id === spaceId)
  assert(space, `ChatSpace ${spaceId} missing from member list`)
  if (space.archivedAt != null) return
  const response = await ctx.call('PUT', `/api/chat-spaces/${spaceId}/archive`, {
    archived: true,
    expectedVersion: space.version,
  })
  assert(response.status >= 200 && response.status < 300,
    `archive ChatSpace failed: HTTP ${response.status}: ${JSON.stringify(response.json)}`)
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
  canonicalId(spaceId, 'spaceId')
  canonicalId(sourceThreadId, 'sourceThreadId')
  canonicalUuid(idempotencyKey, 'idempotencyKey')
  canonicalId(agentId, 'agentId')
  assert((expectedHeadEntryId === null) !== (turnEndEntryId === null), 'exactly one branch cut must be provided')
  if (expectedHeadEntryId !== null) canonicalId(expectedHeadEntryId, 'expectedHeadEntryId')
  if (turnEndEntryId !== null) canonicalId(turnEndEntryId, 'turnEndEntryId')
  assert(typeof title === 'string' && title.trim(), 'title must be non-blank')
  assertInputContents(contents)
  const cut = expectedHeadEntryId !== null ? { expectedHeadEntryId } : { turnEndEntryId }
  const receipt = await chatSpaceMutation(
    ctx,
    'POST',
    `/api/chat-spaces/${encodeURIComponent(spaceId)}/threads/${encodeURIComponent(sourceThreadId)}/branches`,
    {
      headers: { 'Idempotency-Key': idempotencyKey },
      body: { title, ...cut, agentId, contents, useCurrentFiles: false },
    },
  )
  assertExactFields(receipt, ['sessionId', 'threadId', 'commandSequence', 'controlId'], 'Branch receipt')
  canonicalId(receipt.sessionId, 'receipt.sessionId')
  canonicalId(receipt.threadId, 'receipt.threadId')
  canonicalId(receipt.controlId, 'receipt.controlId')
  canonicalId(receipt.commandSequence, 'receipt.commandSequence')
  return receipt
}

/**
 * Session Entry 的读取时费用投影：`usageCost` 永远存在（NON_NULL 全局省略只对 null 生效，DTO 声明 ALWAYS），
 * 未计价/非模型输出时为 null，否则是 {@code {currency, amount}} 且 amount 是精确十进制文本（不做展示舍入）。
 * 费用只是查询投影，绝不进入 payload —— 这里同时锁住这两条事实。
 */
export function assertEntryUsageCost(entry) {
  assert(Object.hasOwn(entry, 'usageCost'), `entry must expose usageCost: ${JSON.stringify(entry)}`)
  function hasCostField(value) {
    return value !== null && typeof value === 'object'
      && (Object.hasOwn(value, 'usageCost') || Object.values(value).some(hasCostField))
  }
  assert(
    entry.payload != null && typeof entry.payload === 'object' && !Array.isArray(entry.payload)
      && !hasCostField(entry.payload),
    `usageCost must not be persisted inside payload: ${JSON.stringify(entry)}`,
  )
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
  return cost
}

/** 校验一条 Session Entry 的核心只读形状（同一 DTO 同时用于 entries 列表与 Thread snapshot.entries）。 */
export function assertSessionEntry(entry, { sessionId } = {}) {
  canonicalId(entry?.entryId, 'entry.entryId')
  canonicalId(entry.sessionId, 'entry.sessionId')
  if (sessionId != null) {
    assert(
      entry.sessionId === canonicalId(sessionId, 'requested sessionId'),
      `entry.sessionId ${entry.sessionId} != requested sessionId ${sessionId}: ${JSON.stringify(entry)}`,
    )
  }
  if (entry.parentEntryId != null) canonicalId(entry.parentEntryId, 'entry.parentEntryId')
  assert(typeof entry.entryType === 'string' && entry.entryType, JSON.stringify(entry))
  assert(
    entry.payload != null && typeof entry.payload === 'object' && !Array.isArray(entry.payload),
    JSON.stringify(entry),
  )
  assertEntryUsageCost(entry)
  return entry
}

export async function getThreadSnapshot(ctx, threadId) {
  canonicalId(threadId, 'threadId')
  const { json } = await ctx.call(
    'GET',
    `/api/harness/threads/${encodeURIComponent(threadId)}`,
  )
  const snapshot = json
  assert(snapshot?.thread, `expected Thread snapshot: ${JSON.stringify(json)}`)
  assert(threadIdOf(snapshot.thread) === threadId, 'snapshot must match the requested Thread')
  assert(!Object.hasOwn(snapshot, 'activeTurnId'), `legacy activeTurnId is not accepted: ${JSON.stringify(snapshot)}`)
  if (snapshot.activeControlId != null) {
    canonicalId(snapshot.activeControlId, 'snapshot.activeControlId')
  }
  if (Object.hasOwn(snapshot, 'jobs')) {
    assert(Array.isArray(snapshot.jobs), 'snapshot.jobs must be an array')
    for (const job of snapshot.jobs) assertJobIdentity(job)
  }
  return snapshot
}

/** KK identifies the originating invocation; NATIVE keeps the runtime's opaque ID. */
function assertJobIdentity({ source, jobId, childThreadId }) {
  assert(source === 'KK' || source === 'NATIVE', 'job.source must be KK|NATIVE')
  if (source === 'KK') {
    canonicalId(jobId, 'job.jobId')
  } else {
    assert(typeof jobId === 'string' && jobId.trim(), 'native job.jobId must be a non-blank string')
  }
  if (childThreadId != null) canonicalId(childThreadId, 'job.childThreadId')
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
 * 只读 Environment 注册表；Environment 数字 id 是 canonical 路由身份，name 是 display name。
 *
 * {@code statusExpiresAt} 是当前状态的只读时间投影（有效连接取 leaseUntil）：
 * 无连接或失效时显式为 null，只提示浏览器按权威数据回读一次，不是固定轮询。
 */
export async function listEnvironments(ctx) {
  const { json } = await ctx.call('GET', '/api/platform/environments')
  const environments = json
  assert(Array.isArray(environments), `expected Environment array: ${JSON.stringify(json)}`)
  for (const environment of environments) {
    canonicalId(environment.id, 'environment.id')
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
 * 更新活动控制目标的 YOLO 开关，不携带 Thread version。返回权威 Thread DTO。
 */
export async function setThreadYolo(ctx, threadId, { controlId, yoloEnabled }) {
  canonicalId(threadId, 'threadId')
  canonicalId(controlId, 'controlId')
  assert(typeof yoloEnabled === 'boolean', 'yoloEnabled must be boolean')
  const { status, json } = await ctx.call(
    'PUT',
    `/api/harness/threads/${encodeURIComponent(threadId)}/yolo`,
    { controlId, yoloEnabled },
  )
  assert(status === 200, `set thread yolo status ${status}: ${JSON.stringify(json)}`)
  const updated = json
  threadIdOf(updated)
  return updated
}

/** 校验一条 StoppedThreadReceiptDTO：身份、边界、计数与仅含 USER_MESSAGE 的 cancelledInputs。 */
function assertStoppedThreadReceipt(receipt) {
  assertExactFields(
    receipt,
    ['threadId', 'stopRequestId', 'stopBoundaryEntryId', 'cancelledCommandCount', 'cancelledInputs'],
    'StoppedThreadReceipt',
  )
  canonicalId(receipt.threadId, 'receipt.threadId')
  canonicalUuid(receipt.stopRequestId, 'receipt.stopRequestId')
  if (receipt.stopBoundaryEntryId != null) {
    canonicalId(receipt.stopBoundaryEntryId, 'receipt.stopBoundaryEntryId')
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
    const sequence = BigInt(canonicalId(input?.sequence, 'cancelledInput.sequence'))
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
export async function stopThread(ctx, threadId, { controlId, stopRequestId, expectedVersion }) {
  const targetThreadId = canonicalId(threadId, 'threadId')
  canonicalId(controlId, 'controlId')
  canonicalUuid(stopRequestId, 'stopRequestId')
  assertDecimalVersion(expectedVersion, 'expectedVersion')
  const path = `/api/harness/threads/${targetThreadId}/stop`
  const { status, json } = await ctx.call(
    'POST',
    path,
    {
      controlId,
      stopRequestId,
      expectedVersion,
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
  canonicalId(threadId, 'threadId')
  const stopRequestId = cid()
  let lastError = null
  for (let attempt = 0; attempt < maxAttempts; attempt += 1) {
    const snapshot = await getThreadSnapshot(ctx, threadId)
    // STOPPED 只表示停止已请求；cleanup 不把请求当作物理退出，也不重复发 stop。
    if (snapshot.thread.executionControl === 'STOPPED' || snapshot.activeControlId == null) {
      return
    }
    try {
      await stopThread(ctx, threadId, {
        controlId: snapshot.activeControlId,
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
 * Java 事实：HarnessToolApprovalDTO {controlId, decision: ALLOW|DENY, decisionId, reason}；actor 由服务端从认证主体解析，
 * 请求体绝不允许携带身份字段（携带即未知字段 → 400）。
 * ALLOWED 恢复为 READY 并请求 TOOL Work，DENIED 终止为 FAILED；Thread version touch 一次。
 */
export async function approveToolInvocation(
  ctx,
  threadId,
  toolInvocationId,
  { controlId, decision, decisionId, reason = null },
) {
  canonicalId(threadId, 'threadId')
  canonicalId(toolInvocationId, 'toolInvocationId')
  const targetControlId = canonicalId(controlId, 'controlId')
  assert(decision === 'ALLOW' || decision === 'DENY', `decision must be ALLOW|DENY: ${decision}`)
  canonicalUuid(decisionId, 'decisionId')
  assert(reason == null || typeof reason === 'string', 'reason must be string|null')
  const { status, json } = await ctx.call(
    'PUT',
    `/api/harness/threads/${encodeURIComponent(threadId)}/tool-invocations/${encodeURIComponent(toolInvocationId)}/approval`,
    { controlId: targetControlId, decision, decisionId, reason },
  )
  assert(status === 200, `approval status ${status}: ${JSON.stringify(json)}`)
  const invocation = json
  assert(invocation?.id && invocation.status, `invalid ToolInvocationDTO: ${JSON.stringify(json)}`)
  canonicalId(invocation.id, 'invocation.id')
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

/** 等待 Thread 收敛；期间若指定工具进入 WAITING_APPROVAL，则批准一次继续执行。 */
export async function waitForQuiescentAllowingTool(
  ctx,
  threadId,
  toolName,
  { timeoutMs = 60_000, intervalMs = 200 } = {},
) {
  const deadline = Date.now() + timeoutMs
  const approved = new Set()
  let last = null
  let quiescentKey = null
  while (Date.now() <= deadline) {
    const snapshot = await getThreadSnapshot(ctx, threadId)
    last = snapshot
    const waiting = (snapshot.toolInvocations || []).find(
      (invocation) =>
        invocation.toolName === toolName
        && invocation.status === 'WAITING_APPROVAL'
        && !approved.has(invocation.id),
    )
    if (waiting) {
      assert(snapshot.activeControlId, `WAITING_APPROVAL ${toolName} missing activeControlId: ${JSON.stringify(snapshot)}`)
      await approveToolInvocation(ctx, threadId, waiting.id, {
        controlId: snapshot.activeControlId,
        decision: 'ALLOW',
        decisionId: cid(),
        reason: null,
      })
      approved.add(waiting.id)
      quiescentKey = null
      await sleep(intervalMs)
      continue
    }
    const observation = observeQuiescentSnapshot(quiescentKey, snapshot)
    if (observation.stable) {
      return snapshot.thread
    }
    quiescentKey = observation.key
    await sleep(intervalMs)
  }
  throw new Error(`thread ${threadId} did not become quiescent: ${JSON.stringify(last)}`)
}

/** 断言持久历史中包含成功的 read 工具结果且携带图片资源，返回该资源块。 */
export function requireReadImageResource(entries) {
  const readResults = []
  for (const entry of entries || []) {
    if (String(entry?.entryType || '').toUpperCase() !== 'MESSAGE') continue
    const message = entry.payload?.message
    if (message?.role !== 'TOOL') continue
    for (const content of message.contents || []) {
      if (content?.type === 'tool_result' && content.toolName === 'read') {
        readResults.push(content)
      }
    }
  }
  const succeeded = readResults.filter((result) => result.error === false)
  assert(succeeded.length > 0, `expected a succeeded read tool_result: ${JSON.stringify(readResults)}`)
  const image = succeeded
    .flatMap((result) => result.contents || [])
    .find(
      (content) =>
        content?.type === 'resource'
        && typeof content.imageTier === 'string'
        && content.imageTier.length > 0
        && content.totalBytes == null,
    )
  assert(image, `expected read tool_result to contain an image resource: ${JSON.stringify(succeeded)}`)
  canonicalUuid(image.fileToken, 'read image fileToken')
  return image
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
  { timeoutMs = 90_000, signal } = {},
) {
  return waitForModelDeltaAfterEventSubscribed(
    ctx,
    threadId,
    startWork,
    { timeoutMs, signal },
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
  { timeoutMs = 90_000, signal } = {},
) {
  return waitForModelDeltaAfterEventSubscribed(
    ctx,
    threadId,
    startWork,
    { timeoutMs, signal },
    parseModelContentDelta,
    'MODEL_DELTA/TEXT_DELTA or THINKING_DELTA',
  )
}

async function waitForModelDeltaAfterEventSubscribed(
  ctx,
  threadId,
  startWork,
  { timeoutMs, signal: callerSignal },
  parseDelta,
  description,
) {
  const expectedThreadId = canonicalId(threadId, 'threadId')
  assert(typeof startWork === 'function', 'startWork must be a function')
  assert(typeof parseDelta === 'function', 'parseDelta must be a function')
  assert(typeof description === 'string' && description, 'description must be non-blank')
  assert(typeof ctx?.openWebSocket === 'function', 'E2E context must expose openWebSocket(path)')
  assert(Number.isFinite(timeoutMs) && timeoutMs > 0, `invalid event timeout: ${timeoutMs}`)

  const deadline = Date.now() + timeoutMs
  const controller = new AbortController()
  const waitSignal = callerSignal ? AbortSignal.any([callerSignal, controller.signal]) : controller.signal
  waitSignal.throwIfAborted()
  const socket = ctx.openWebSocket('/ws/client')
  let closed = false
  const closeSocket = () => {
    if (closed) return
    closed = true
    try {
      socket.close()
    } catch {
      // Connection may already be closed by the remote endpoint.
    }
  }
  let startWait
  try {
    await waitForSocketOpen(socket, deadline, waitSignal)
    waitSignal.throwIfAborted()
    socket.send(JSON.stringify({
      type: 'subscribe',
      resource: { kind: 'thread', id: expectedThreadId },
    }))
    await waitForApplicationEvent(
      socket,
      deadline,
      waitSignal,
      (frame) => {
        if (
          frame?.type === 'subscribed'
          && sameThreadResource(frame.resource, expectedThreadId)
          && frame.cursor === '0'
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
      waitSignal,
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
    ).finally(closeSocket)
    // Observe both failures immediately, including a socket error before the Start HTTP reply.
    startWait = Promise.resolve().then(() => {
      waitSignal.throwIfAborted()
      return startWork()
    })
    const [signal, startResult] = await Promise.all([deltaWait, startWait])
    return { signal, startResult }
  } finally {
    controller.abort()
    closeSocket()
    // Do not let case cleanup race an already submitted Start whose result is not known yet.
    if (startWait) await Promise.allSettled([startWait])
  }
}

// ---------- 应用事件 WebSocket 辅助 ----------

function waitForSocketOpen(socket, deadline, signal) {
  signal.throwIfAborted()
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
    const onAbort = () => finish(reject, signal.reason)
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
  signal.throwIfAborted()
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
    const onAbort = () => finish(reject, signal.reason)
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
    || !isCanonicalId(envelope.subjectId)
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
