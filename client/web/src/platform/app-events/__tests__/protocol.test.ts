import { describe, expect, it } from 'vitest'
import {
  decodeServerMessage,
  encodeClientMessage,
  INVALID_EVENT_PAYLOAD,
} from '@/platform/app-events/protocol'

const THREAD_ID = '11111111-2222-4333-8444-555555555555'
const threadResource = { kind: 'thread', id: THREAD_ID } as const
const treeResource = { kind: 'thread-tree', id: THREAD_ID } as const
const interactionsResource = { kind: 'interactions' } as const
const environmentsResource = { kind: 'environments' } as const
const chatSpaceResource = { kind: 'chat-space', id: THREAD_ID } as const
const chatSpaceTreeResource = { kind: 'chat-space-tree', id: THREAD_ID } as const
const chatSpacesResource = { kind: 'chat-spaces' } as const
const EVENT_NODE_ID = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const CONNECTION_ID = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
const BROWSER_SESSION_ID = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd'
const ENVIRONMENT_ID = 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee'
const VIEW_ID = 'ffffffff-ffff-4fff-8fff-ffffffffffff'
const CLAIM_ID = '99999999-9999-4999-8999-999999999999'
const HEAD_ID = '11111111-2222-4333-8444-555555555556'
const SESSION_ID = '11111111-2222-4333-8444-555555555557'
const AGENT_ID = '11111111-2222-4333-8444-555555555558'
const MODEL_ID = '11111111-2222-4333-8444-555555555559'

function threadSnapshot(version = '43') {
  return {
    thread: {
      threadId: THREAD_ID, name: 'Thread', sessionId: SESSION_ID, rootThreadId: THREAD_ID,
      parentThreadId: null, headEntryId: HEAD_ID, version, yoloEnabled: false,
      status: 'IDLE', executionControl: 'RUNNABLE',
      branchSettings: {
        agentId: AGENT_ID, agentName: 'agent', driver: 'builtin', execution: null, modelName: null, variant: null,
      }, contextWindow: 200_000, createdAt: 0, updatedAt: 0,
    },
    activeControlId: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
    baseEntryId: null, entries: [], queuedCommands: [], activeAssistantOutput: null,
    jobs: [], generationFailures: [], toolInvocations: [], stopReceipts: [], unconfirmedExecutions: [],
  }
}

/** 期望的资源级坏载荷错误：只带稳定码与该资源/事件名，不回显任何载荷内容。 */
function invalidPayload(
  resource: Record<string, unknown>,
  kind: string,
  name: string,
) {
  return {
    type: 'error',
    resource,
    code: INVALID_EVENT_PAYLOAD,
    message: `received an invalid ${kind} ${name} payload for this resource`,
  }
}

it('decodes the Local runtime capability update and rejects a non-boolean capability', () => {
  const localRuntimeCapabilities = {
    runtime: 'claude', version: '2.1.330', steer: true, answer: true, approvals: true, compact: true, nativeAgent: true,
  }
  const frame = {
    type: 'event', resource: threadResource, name: 'snapshot',
    data: { ...threadSnapshot(), localRuntimeCapabilities },
  }
  expect(decodeServerMessage(JSON.stringify(frame))).toEqual(frame)
  expect(decodeServerMessage(JSON.stringify({
    ...frame,
    data: { ...frame.data, localRuntimeCapabilities: { ...localRuntimeCapabilities, steer: 'true' } },
  }))).toEqual(invalidPayload(threadResource, 'thread', 'snapshot'))
})

it('accepts a live thread update with null execution and rejects old settings shapes', () => {
  const snapshot = threadSnapshot('44')
  const frame = (data: unknown) => ({ type: 'event', resource: threadResource, name: 'snapshot', data })
  expect(decodeServerMessage(JSON.stringify(frame(snapshot)))).toEqual(frame(snapshot))

  const oldBranch = {
    ...snapshot,
    thread: {
      ...snapshot.thread,
      branchSettings: { agentName: 'agent', execution: { driver: 'builtin', settings: { modelName: 'model' } } },
    },
  }
  expect(decodeServerMessage(JSON.stringify(frame(oldBranch))))
    .toEqual(invalidPayload(threadResource, 'thread', 'snapshot'))

  const oldBuiltin = {
    ...snapshot,
    thread: {
      ...snapshot.thread,
      branchSettings: {
        ...snapshot.thread.branchSettings,
        execution: { driver: 'builtin', settings: { modelName: 'model' }, modelName: 'model' },
      },
    },
  }
  expect(decodeServerMessage(JSON.stringify(frame(oldBuiltin))))
    .toEqual(invalidPayload(threadResource, 'thread', 'snapshot'))
})

it('validates native tool contents, jobs and estimated cost', () => {
  const tool = { toolCallId: 'call', toolName: 'Read', rendererKey: 'native', argumentsJson: '{}', status: null, resultText: null, detailsJson: '{}' }
  const job = { waitingJobs: null, jobId: 'job', kind: 'SUBAGENT', status: 'RUNNING', title: 'test', toolCallId: null, agent: null, model: null, activity: null, turns: null, toolCalls: null, childThreadId: null, startedAt: 1, deadlineAt: null, stoppable: true }
  const snapshot = { ...threadSnapshot(), jobs: [job], activeAssistantOutput: {
    generationId: HEAD_ID, turnStartEntryId: HEAD_ID, requestHeadEntryId: HEAD_ID, status: 'RUNNING', attempt: 1, sequence: '0',
    contents: [{ type: 'tool', tool }, { type: 'text', text: 'hello' }], error: null, resultEntryId: null, createdAt: 1, updatedAt: 1,
  }, entries: [{ entryId: HEAD_ID, sessionId: SESSION_ID, parentEntryId: null, entryType: 'MESSAGE', payload: {}, createdAt: 1, usageCost: { currency: 'USD', amount: '1', estimated: true } }] }
  const frame = { type: 'event', resource: threadResource, name: 'snapshot', data: snapshot }
  expect(decodeServerMessage(JSON.stringify(frame))).toEqual(frame)
  const badContents = [{ type: 'tool' }, { type: 'text' }, { type: 'thinking', text: null }, { type: 'tool', tool: { ...tool, status: 'BAD' } }, { type: 'tool', tool: { ...tool, resultText: 1 } }, { type: 'tool', tool: { ...tool, detailsJson: 1 } }]
  for (const content of badContents) expect(decodeServerMessage(JSON.stringify({ ...frame, data: { ...snapshot, activeAssistantOutput: { ...snapshot.activeAssistantOutput, contents: [content] } } }))).toEqual(invalidPayload(threadResource, 'thread', 'snapshot'))
  for (const invalid of [{ kind: 'BAD' }, { status: 'BAD' }, { turns: -1 }, { childThreadId: 'bad' }, { deadlineAt: 'bad' }, { stoppable: null }, { agent: 1 }]) {
    expect(decodeServerMessage(JSON.stringify({ ...frame, data: { ...snapshot, jobs: [{ ...job, ...invalid }] } }))).toEqual(invalidPayload(threadResource, 'thread', 'snapshot'))
  }
})

describe('encodeClientMessage', () => {
  it('encodes Thread catch-up cursors and preserves other resource subscribe frames', () => {
    expect(JSON.parse(encodeClientMessage({
      type: 'subscribe', resource: threadResource, afterEntryId: HEAD_ID,
    }))).toEqual({ type: 'subscribe', resource: threadResource, afterEntryId: HEAD_ID })
    expect(
      JSON.parse(encodeClientMessage({ type: 'subscribe', resource: threadResource })),
    ).toEqual({ type: 'subscribe', resource: threadResource })
    expect(
      JSON.parse(
        encodeClientMessage({ type: 'unsubscribe', resource: chatSpaceTreeResource }),
      ),
    ).toEqual({ type: 'unsubscribe', resource: chatSpaceTreeResource })
    expect(
      JSON.parse(encodeClientMessage({ type: 'subscribe', resource: treeResource })),
    ).toEqual({ type: 'subscribe', resource: treeResource })
    expect(
      JSON.parse(encodeClientMessage({ type: 'refresh', resource: treeResource })),
    ).toEqual({ type: 'refresh', resource: treeResource })
    expect(
      JSON.parse(
        encodeClientMessage({ type: 'subscribe', resource: interactionsResource }),
      ),
    ).toEqual({ type: 'subscribe', resource: interactionsResource })
    expect(
      JSON.parse(
        encodeClientMessage({ type: 'subscribe', resource: environmentsResource }),
      ),
    ).toEqual({ type: 'subscribe', resource: environmentsResource })
    expect(JSON.parse(encodeClientMessage({ type: 'subscribe', resource: chatSpaceResource })))
      .toEqual({ type: 'subscribe', resource: chatSpaceResource })
    expect(JSON.parse(encodeClientMessage({ type: 'subscribe', resource: chatSpacesResource })))
      .toEqual({ type: 'subscribe', resource: chatSpacesResource })
  })
})

describe('connection identity and ide-use', () => {
  it('decodes the connected first frame and rejects unknown fields or malformed identities', () => {
    const connected = {
      type: 'connected',
      eventNodeId: EVENT_NODE_ID,
      connectionId: CONNECTION_ID,
      heartbeatIntervalMillis: '20000',
    }
    expect(decodeServerMessage(JSON.stringify(connected))).toEqual({
      type: 'connected',
      eventNodeId: EVENT_NODE_ID,
      connectionId: CONNECTION_ID,
      heartbeatIntervalMillis: '20000',
    })
    expect(decodeServerMessage(JSON.stringify({ ...connected, version: 2 }))).toBeNull()
    expect(
      decodeServerMessage(JSON.stringify({ ...connected, connectionId: CONNECTION_ID.toUpperCase() })),
    ).toBeNull()
    expect(decodeServerMessage(JSON.stringify({ ...connected, extra: true }))).toBeNull()
  })

  it('decodes heartbeatIntervalMillis as a canonical positive millisecond string within safe integer range', () => {
    const connected = {
      type: 'connected',
      eventNodeId: EVENT_NODE_ID,
      connectionId: CONNECTION_ID,
      heartbeatIntervalMillis: '20000',
    }
    // canonical 正十进制字符串；边界值是 Number.MAX_SAFE_INTEGER。
    expect(
      decodeServerMessage(
        JSON.stringify({ ...connected, heartbeatIntervalMillis: '9007199254740991' }),
      ),
    ).toMatchObject({ heartbeatIntervalMillis: '9007199254740991' })
    for (const bad of ['0', '-1', '01', '1.0', '9007199254740992', 20000, undefined]) {
      expect(
        decodeServerMessage(JSON.stringify({ ...connected, heartbeatIntervalMillis: bad })),
      ).toBeNull()
    }
  })

  it('decodes ide-use-accepted only with canonical positive signed-64 revision and strict intents', () => {
    expect(
      decodeServerMessage(
        JSON.stringify({
          type: 'ide-use-accepted',
          revision: '9223372036854775807',
          intents: [{ viewId: VIEW_ID, claimId: CLAIM_ID, intentRevision: '42' }],
        }),
      ),
    ).toEqual({
      type: 'ide-use-accepted',
      revision: '9223372036854775807',
      intents: [{ viewId: VIEW_ID, claimId: CLAIM_ID, intentRevision: '42' }],
    })
    expect(
      decodeServerMessage(
        JSON.stringify({ type: 'ide-use-accepted', revision: '1', intents: [] }),
      ),
    ).toEqual({ type: 'ide-use-accepted', revision: '1', intents: [] })
    for (const revision of [0, '0', '01', '-1', '1.0', '9223372036854775808', undefined]) {
      expect(
        decodeServerMessage(JSON.stringify({ type: 'ide-use-accepted', revision, intents: [] })),
      ).toBeNull()
    }
    expect(decodeServerMessage(JSON.stringify({ type: 'ide-use-accepted', revision: '1' }))).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({
          type: 'ide-use-accepted',
          revision: '1',
          intents: [
            { viewId: VIEW_ID, claimId: CLAIM_ID, intentRevision: '1' },
            { viewId: VIEW_ID, claimId: CLAIM_ID, intentRevision: '1' },
          ],
        }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({
          type: 'ide-use-accepted',
          revision: '1',
          intents: [{ viewId: VIEW_ID, claimId: CLAIM_ID, intentRevision: '1', extra: 1 }],
        }),
      ),
    ).toBeNull()
  })

  it('encodes an ide-use frame with bound and pending action items for the wire', () => {
    const frame = {
      type: 'ide-use' as const,
      browserSessionId: BROWSER_SESSION_ID,
      revision: '1',
      publicKey: 'A'.repeat(43),
      views: [
        { environmentId: ENVIRONMENT_ID, viewId: VIEW_ID, claimId: CLAIM_ID, bindingEpoch: '3' },
        { environmentId: ENVIRONMENT_ID, viewId: THREAD_ID, claimId: CLAIM_ID, action: 'create' as const, directory: '/srv/app' },
      ],
    }
    expect(JSON.parse(encodeClientMessage(frame))).toEqual(frame)
  })

  it('encodes file-grant and P2P signaling client messages', () => {
    const fileGrant = {
      type: 'file-grant' as const, requestId: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
      publicKey: 'A'.repeat(43), mode: 'read' as const,
      chatSpaceId: ENVIRONMENT_ID, operationId: THREAD_ID, receiptId: VIEW_ID,
    }
    const p2pOffer = {
      type: 'p2p-offer' as const, signalId: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',
      environmentId: ENVIRONMENT_ID, daemonInstanceId: VIEW_ID,
      publicKey: 'A'.repeat(43), offer: 'v=0\\r\\n',
    }
    expect(JSON.parse(encodeClientMessage(fileGrant))).toEqual(fileGrant)
    expect(JSON.parse(encodeClientMessage(p2pOffer))).toEqual(p2pOffer)
  })
})

describe('file grant and P2P protocol', () => {
  const requestId = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
  const signalId = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
  const grant = {
    environmentId: ENVIRONMENT_ID,
    daemonInstanceId: 'cccccccc-cccc-4ccc-8ccc-cccccccccccc',
    daemonPublicKey: 'A'.repeat(42) + 'A',
    p2p: { stunUrls: ['stun:stun.example.net:3478'] },
  }

  it('decodes grants and preserved failure status errors with exact shapes', () => {
    expect(decodeServerMessage(JSON.stringify({ type: 'file-grant-result', requestId, grant })))
      .toEqual({ type: 'file-grant-result', requestId, grant })
    for (const status of ['DENIED', 'OFFLINE', 'EXPIRED', 'UNAVAILABLE', 'INVALID_METADATA', 'FAILED']) {
      expect(decodeServerMessage(JSON.stringify({ type: 'file-grant-result', requestId, status })))
        .toEqual({ type: 'file-grant-result', requestId, status })
    }
    expect(decodeServerMessage(JSON.stringify({ type: 'file-grant-result', requestId, status: 'UNKNOWN' }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify({ type: 'file-grant-result', requestId, status: 'EXPIRED', grant })))
      .toBeNull()
    expect(decodeServerMessage(JSON.stringify({ type: 'file-grant-result', requestId, grant, extra: true })))
      .toBeNull()
    expect(decodeServerMessage(JSON.stringify({
      type: 'file-grant-result', requestId,
      grant: { ...grant, daemonPublicKey: 'not-a-key' },
    }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify({
      type: 'file-grant-result', requestId,
      grant: { ...grant, p2p: { stunUrls: [''] } },
    }))).toBeNull()
  })

  it('decodes P2P answer and failure variants and rejects malformed frames', () => {
    expect(decodeServerMessage(JSON.stringify({ type: 'p2p-answer', signalId, answer: 'v=0\\r\\n' })))
      .toEqual({ type: 'p2p-answer', signalId, answer: 'v=0\\r\\n' })
    expect(decodeServerMessage(JSON.stringify({ type: 'p2p-answer', signalId, failure: 'OFFLINE' })))
      .toEqual({ type: 'p2p-answer', signalId, failure: 'OFFLINE' })
    expect(decodeServerMessage(JSON.stringify({ type: 'p2p-answer', signalId, failure: 'x', answer: 'v=0' }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify({ type: 'p2p-answer', signalId: 'invalid', answer: 'v=0' }))).toBeNull()
  })
})

describe('decodeServerMessage', () => {
  it('decodes the connection-level heartbeat with an exact field set', () => {
    expect(
      decodeServerMessage(JSON.stringify({  type: 'heartbeat' })),
    ).toEqual({ type: 'heartbeat' })
    expect(
      decodeServerMessage(JSON.stringify({  type: 'heartbeat', extra: true })),
    ).toBeNull()
  })

  it('requires the Thread subscribed ack cursor to be zero', () => {
    expect(
      decodeServerMessage(
        JSON.stringify({ type: 'subscribed', resource: threadResource, cursor: '0' }),
      ),
    ).toEqual({ type: 'subscribed', resource: threadResource, cursor: '0' })
    expect(decodeServerMessage(JSON.stringify({ type: 'subscribed', resource: threadResource, cursor: '42' }))).toBeNull()
  })

  it('decodes hint-resource subscribed frames with the mandatory zero cursor', () => {
    for (const resource of [interactionsResource, environmentsResource, { kind: 'actor-threads' }]) {
      expect(
        decodeServerMessage(
          JSON.stringify({  type: 'subscribed', resource, cursor: '0' }),
        ),
      ).toEqual({ type: 'subscribed', resource, cursor: '0' })
      // 提示型资源没有持久游标：非零 ack 一律拒绝。
      expect(
        decodeServerMessage(
          JSON.stringify({  type: 'subscribed', resource, cursor: '1' }),
        ),
      ).toBeNull()
    }
  })

  it('decodes versioned ChatSpace tree snapshots and rejects cursor mismatches', () => {
    // The production NON_NULL mapper omits the root group's parent and a root session’s group.
    const data = { treeVersion: '7', groups: [{ id: THREAD_ID, name: 'Root', position: 0 }],
      sessions: [{ workspaceMode: 'EXISTING', id: SESSION_ID, position: 0, title: 'Session', threads: [], cwd: '/work', environmentId: ENVIRONMENT_ID, createdByUserId: THREAD_ID }] }
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: chatSpaceTreeResource, name: 'snapshot', data, cursor: '7',
    }))).toEqual({ type: 'event', resource: chatSpaceTreeResource, name: 'snapshot', data, cursor: '7' })
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: chatSpaceTreeResource, name: 'snapshot', data, cursor: '6',
    }))).toEqual(invalidPayload(chatSpaceTreeResource, 'chat-space-tree', 'snapshot'))
    for (const sessions of [
      [{ ...data.sessions[0], workspaceMode: 'MANAGED', cwd: '/unexpected' }],
      [{ ...data.sessions[0], workspaceMode: 'EXISTING', cwd: null }],
      [{ id: SESSION_ID, position: 0, title: 'Session', threads: [], cwd: '/work', environmentId: ENVIRONMENT_ID, createdByUserId: THREAD_ID }],
    ]) {
      expect(decodeServerMessage(JSON.stringify({
        type: 'event', resource: chatSpaceTreeResource, name: 'snapshot', data: { ...data, sessions }, cursor: '7',
      }))).toEqual(invalidPayload(chatSpaceTreeResource, 'chat-space-tree', 'snapshot'))
    }
    const frame = (sessions: unknown[]) => JSON.stringify({
      type: 'event', resource: chatSpaceTreeResource, name: 'snapshot', cursor: '7',
      data: { ...data, sessions },
    })
    expect(decodeServerMessage(frame([{ ...data.sessions[0], workspaceMode: 'UNKNOWN' }])))
      .toEqual(invalidPayload(chatSpaceTreeResource, 'chat-space-tree', 'snapshot'))
    expect(decodeServerMessage(frame([{
      ...data.sessions[0], workspaceMode: 'MANAGED', cwd: null,
      threads: [{ id: THREAD_ID, title: 'Main' }],
    }]))).toEqual(invalidPayload(chatSpaceTreeResource, 'chat-space-tree', 'snapshot'))
    expect(decodeServerMessage(frame([{
      ...data.sessions[0], workspaceMode: 'MANAGED', cwd: null,
      threads: [{ id: THREAD_ID, title: 'Main', cwd: '/managed/worktree' }],
    }]))).toEqual(expect.objectContaining({ name: 'snapshot' }))
    const legacyBranches = {
      ...data,
      sessions: [{ id: SESSION_ID, position: 0, title: 'Session', branches: [], cwd: '/work', environmentId: ENVIRONMENT_ID, createdByUserId: THREAD_ID }],
    }
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: chatSpaceTreeResource, name: 'snapshot', data: legacyBranches, cursor: '7',
    }))).toEqual(invalidPayload(chatSpaceTreeResource, 'chat-space-tree', 'snapshot'))
  })

  it('decodes execution-tree baselines and deltas with opaque cursors', () => {
    const cursor = 'a'.repeat(64)
    const node = {
      threadId: THREAD_ID, kind: 'USER',
      parentThreadId: null,
      name: 'root',
      agentId: AGENT_ID,
      agentName: 'agent',
      driver: 'builtin',
      execution: { driver: 'builtin', settings: { modelId: MODEL_ID, variant: null }, modelName: 'model' },
      modelName: 'model',
      variant: null,
      status: 'IDLE',
      executionControl: 'RUNNABLE',
      turnCount: 0,
      toolCallCount: 0,
      outcome: null,
      updatedAt: 0,
    }
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: treeResource, name: 'snapshot', cursor, data: { nodes: [node] },
    }))).toEqual({
      type: 'event', resource: treeResource, name: 'snapshot', cursor, data: { nodes: [node] },
    })
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: treeResource, name: 'snapshot', data: { nodes: [node] }, cursor: '1',
    }))).toEqual(invalidPayload(treeResource, 'thread-tree', 'snapshot'))
    const delta = { type: 'event', resource: treeResource, name: 'delta', cursor: 'b'.repeat(64),
      data: { fromCursor: cursor, nodes: [node], removedThreadIds: [] } }
    expect(decodeServerMessage(JSON.stringify(delta))).toEqual(delta)
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: treeResource, name: 'snapshot', cursor, data: { nodes: [{ ...node, extra: true }] },
    }))).toEqual(invalidPayload(treeResource, 'thread-tree', 'snapshot'))
  })

  it('decodes global hint-resource changed events without a cursor', () => {
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'event',
          resource: interactionsResource,
          name: 'changed',
          data: { rootThreadId: THREAD_ID },
        }),
      ),
    ).toEqual({
      type: 'event',
      resource: interactionsResource,
      name: 'changed',
      data: { rootThreadId: THREAD_ID },
    })
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'event',
          resource: environmentsResource,
          name: 'changed',
          data: {},
        }),
      ),
    ).toEqual({ type: 'event', resource: environmentsResource, name: 'changed', data: {} })
  })

  it('decodes resync frames', () => {
    expect(
      decodeServerMessage(JSON.stringify({  type: 'resync', resource: chatSpaceTreeResource })),
    ).toEqual({ type: 'resync', resource: chatSpaceTreeResource })
    expect(
      decodeServerMessage(JSON.stringify({  type: 'resync', resource: treeResource })),
    ).toEqual({ type: 'resync', resource: treeResource })
  })

  it('decodes snapshot-ref frames: Thread carries a top-level version, the tree does not', () => {
    expect(
      decodeServerMessage(
        JSON.stringify({
          type: 'snapshot-ref',
          resource: threadResource,
          fingerprint: 'a'.repeat(64),
          version: '9223372036854775807',
        }),
      ),
    ).toEqual({ type: 'snapshot-ref', resource: threadResource, fingerprint: 'a'.repeat(64), version: '9223372036854775807' })
    expect(
      decodeServerMessage(JSON.stringify({ type: 'snapshot-ref', resource: treeResource })),
    ).toEqual({ type: 'snapshot-ref', resource: treeResource })
  })

  it('rejects snapshot-ref frames without the resource-specific top-level version', () => {
    // Thread 的 version 必带（顶层）、必须是 canonical 非负十进制字符串。
    for (const frame of [
      { type: 'snapshot-ref', resource: threadResource },
      { type: 'snapshot-ref', resource: threadResource, version: '1' },
      { type: 'snapshot-ref', resource: threadResource, version: '1', fingerprint: 'A'.repeat(64) },
      { type: 'snapshot-ref', resource: treeResource, fingerprint: 'a'.repeat(64) },
      { type: 'snapshot-ref', resource: threadResource, fingerprint: 'a'.repeat(64), version: 43 },
      { type: 'snapshot-ref', resource: threadResource, fingerprint: 'a'.repeat(64), version: '01' },
      { type: 'snapshot-ref', resource: threadResource, fingerprint: 'a'.repeat(64), version: '' },
      // version 不能藏在 resource 里。
      { type: 'snapshot-ref', resource: { ...threadResource, version: '1' } },
      // 执行树没有 version。
      { type: 'snapshot-ref', resource: treeResource, version: '1' },
      // 其他资源不会以整帧溢出形式出现。
      { type: 'snapshot-ref', resource: chatSpaceResource },
      { type: 'snapshot-ref', resource: { kind: 'thread', id: 'not-a-uuid' }, version: '1' },
      // 字段集精确：不得混入 event 的字段。
      { type: 'snapshot-ref', resource: threadResource, fingerprint: 'a'.repeat(64), version: '1', name: 'snapshot' },
      { type: 'snapshot-ref', resource: threadResource, fingerprint: 'a'.repeat(64), version: '1', cursor: '1' },
    ]) {
      expect(decodeServerMessage(JSON.stringify(frame))).toBeNull()
    }
  })

  it('synthesizes a sanitized resource error for a routable but corrupt payload', () => {
    // 坏载荷可定位资源：解码器直接返回该资源的稳定错误，不回显任何载荷值。
    const message = decodeServerMessage(JSON.stringify({
      type: 'event',
      resource: threadResource,
      name: 'snapshot',
      data: { ...threadSnapshot(), version: 987654321 },
    }))
    expect(message).toEqual({
      type: 'error',
      resource: threadResource,
      code: INVALID_EVENT_PAYLOAD,
      message: 'received an invalid thread snapshot payload for this resource',
    })
    // 载荷值（错误值 987654321 与其它业务字段）不会进入报文。
    expect(JSON.stringify(message)).not.toContain('987654321')
    // cursor 值不合法、data 形状不合法同样属于资源级错误。
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: chatSpaceTreeResource, name: 'snapshot', data: { groups: [], sessions: [], treeVersion: '3' }, cursor: '4',
    }))).toEqual({
      type: 'error', resource: chatSpaceTreeResource, code: INVALID_EVENT_PAYLOAD,
      message: 'received an invalid chat-space-tree snapshot payload for this resource',
    })
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: chatSpaceTreeResource, name: 'snapshot', data: { groups: [], sessions: [], treeVersion: '03' }, cursor: '03',
    }))).toEqual({
      type: 'error', resource: chatSpaceTreeResource, code: INVALID_EVENT_PAYLOAD,
      message: 'received an invalid chat-space-tree snapshot payload for this resource',
    })
  })

  it('still fails strictly when the frame cannot locate a resource', () => {
    for (const raw of [
      'not json',
      '',
      'null',
      '[]',
      JSON.stringify({ type: 'unknown' }),
      JSON.stringify({ type: 'event' }),
      // 外层字段集不精确。
      JSON.stringify({ type: 'event', resource: threadResource, name: 'snapshot', data: {}, extra: 1 }),
      JSON.stringify({ type: 'event', resource: threadResource, name: 'snapshot' }),
      // 非法 resource。
      JSON.stringify({ type: 'event', resource: { kind: 'thread' }, name: 'snapshot', data: {} }),
      JSON.stringify({ type: 'event', resource: { kind: 'file', id: THREAD_ID }, name: 'snapshot', data: {} }),
      // 非法 resource/name 组合。
      JSON.stringify({ type: 'event', resource: threadResource, name: 'delta', data: {} }),
      JSON.stringify({ type: 'event', resource: chatSpaceTreeResource, name: 'changed', data: {} }),
      JSON.stringify({ type: 'event', resource: threadResource, name: 'unknown', data: {} }),
      // cursor 出现与否与组合不符：属于连接级违规，不得被降级为资源错误。
      JSON.stringify({ type: 'event', resource: threadResource, name: 'snapshot', data: threadSnapshot(), cursor: '43' }),
      JSON.stringify({ type: 'event', resource: treeResource, name: 'snapshot', data: { nodes: [] } }),
      JSON.stringify({ type: 'event', resource: chatSpaceTreeResource, name: 'snapshot', data: { groups: [], sessions: [], treeVersion: '3' } }),
    ]) {
      expect(decodeServerMessage(raw)).toBeNull()
    }
  })

  it('uses a stable sanitized code for resource-local payload failures', () => {
    expect(INVALID_EVENT_PAYLOAD).toBe('INVALID_EVENT_PAYLOAD')
  })

  it('accepts the Environment name carried by Threads whose Agent is bound to an Environment', () => {
    const snapshot = threadSnapshot()
    const bound = (name: unknown) => ({
      ...snapshot,
      thread: {
        ...snapshot.thread,
        branchSettings: { ...snapshot.thread.branchSettings, agentEnvironmentName: name },
      },
    })
    const frame = (data: unknown) => ({ type: 'event', resource: threadResource, name: 'snapshot', data })
    expect(decodeServerMessage(JSON.stringify(frame(bound('archlinux'))))).toEqual(frame(bound('archlinux')))
    expect(decodeServerMessage(JSON.stringify(frame(bound(1))))).toEqual(invalidPayload(threadResource, 'thread', 'snapshot'))

    const node = {
      agentEnvironmentName: 'archlinux', threadId: THREAD_ID, kind: 'USER', parentThreadId: null, name: 'root',
      agentId: AGENT_ID, agentName: 'agent', driver: 'local', execution: { driver: 'local', settings: { model: 'local-model' }, modelName: 'local-model' },
      modelName: 'local-model', variant: null, status: 'RUNNING', executionControl: 'RUNNABLE',
      turnCount: 1, toolCallCount: 0, outcome: null, updatedAt: 0,
    }
    const tree = (value: unknown) => ({
      type: 'event', resource: treeResource, name: 'snapshot', cursor: 'a'.repeat(64), data: { nodes: [value] },
    })
    expect(decodeServerMessage(JSON.stringify(tree(node)))).toEqual(tree(node))
    expect(decodeServerMessage(JSON.stringify(tree({ ...node, agentEnvironmentName: 1 }))))
      .toEqual(invalidPayload(treeResource, 'thread-tree', 'snapshot'))
  })

  it('decodes thread snapshot and realtime frames with their distinct cursor rules', () => {
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: threadResource, name: 'snapshot', data: threadSnapshot(),
    }))).toEqual({
      type: 'event', resource: threadResource, name: 'snapshot', data: threadSnapshot(),
    })
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: threadResource, name: 'snapshot', data: threadSnapshot(), cursor: '43',
    }))).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'event',
          resource: threadResource,
          name: 'realtime',
          data: { type: 'MODEL_DELTA', threadId: THREAD_ID, sequence: 1 },
        }),
      ),
    ).toEqual({
      type: 'event',
      resource: threadResource,
      name: 'realtime',
      data: { type: 'MODEL_DELTA', threadId: THREAD_ID, sequence: 1 },
    })
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'event',
          resource: chatSpaceTreeResource,
          name: 'snapshot',
          data: { groups: [], sessions: [], treeVersion: '3' },
          cursor: '3',
        }),
      ),
    ).toEqual({
      type: 'event',
      resource: chatSpaceTreeResource,
      name: 'snapshot',
      data: { groups: [], sessions: [], treeVersion: '3' },
      cursor: '3',
    })
  })

  it('decodes only the public unconfirmed execution summary', () => {
    const summary = {
      executionId: CLAIM_ID, kind: 'TOOL', registeredAt: 0,
      controlId: EVENT_NODE_ID, actorId: CONNECTION_ID, expectedVersion: '43',
    }
    const frame = {
      type: 'event', resource: threadResource, name: 'snapshot',
      data: { ...threadSnapshot(), unconfirmedExecutions: [summary] },
    }
    expect(decodeServerMessage(JSON.stringify(frame))).toEqual(frame)
    const withoutIdentity = {
      ...frame, data: { ...frame.data, unconfirmedExecutions: [{ ...summary, controlId: null, actorId: null }] },
    }
    expect(decodeServerMessage(JSON.stringify(withoutIdentity))).toEqual(withoutIdentity)
    for (const invalid of [{ ...summary, expectedVersion: 43 }, { ...summary, invocationId: HEAD_ID }]) {
      expect(decodeServerMessage(JSON.stringify({
        ...frame, data: { ...frame.data, unconfirmedExecutions: [invalid] },
      }))).toEqual(invalidPayload(threadResource, 'thread', 'snapshot'))
    }
  })

  it('decodes the resource-scoped thread-tree snapshot failure signal', () => {
    expect(decodeServerMessage(JSON.stringify({
      type: 'error',
      resource: treeResource,
      code: 'TREE_SNAPSHOT_FAILED',
      message: 'authoritative thread-tree snapshot failed',
    }))).toEqual({
      type: 'error',
      resource: treeResource,
      code: 'TREE_SNAPSHOT_FAILED',
      message: 'authoritative thread-tree snapshot failed',
    })
  })

  it('decodes error frames with code/message, with and without a resource', () => {
    expect(
      decodeServerMessage(
        JSON.stringify({  type: 'error', code: 'INTERNAL', message: 'boom' }),
      ),
    ).toEqual({ type: 'error', code: 'INTERNAL', message: 'boom' })
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'error',
          resource: threadResource,
          code: 'RESOURCE_NOT_FOUND',
          message: 'boom',
        }),
      ),
    ).toEqual({
      type: 'error',
      resource: threadResource,
      code: 'RESOURCE_NOT_FOUND',
      message: 'boom',
    })
  })

  it('rejects malformed JSON and non-object frames', () => {
    expect(decodeServerMessage('not json')).toBeNull()
    expect(decodeServerMessage('')).toBeNull()
    expect(decodeServerMessage('null')).toBeNull()
    expect(decodeServerMessage('[]')).toBeNull()
    expect(decodeServerMessage('"string"')).toBeNull()
  })

  it('rejects frames with unknown fields including version', () => {
    const frame = { type: 'resync', resource: threadResource }
    expect(decodeServerMessage(JSON.stringify({ ...frame, version: 2 }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify({ ...frame, version: 1 }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify({ ...frame, version: '1' }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify(frame))).toEqual(frame)
  })

  it('rejects unknown types and malformed resources', () => {
    expect(decodeServerMessage(JSON.stringify({  type: 'unknown' }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify({  type: 'subscribed' }))).toBeNull()
    expect(
      decodeServerMessage(JSON.stringify({  type: 'subscribed', resource: {} })),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({  type: 'subscribed', resource: { kind: 'file', id: THREAD_ID } }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({  type: 'subscribed', resource: { kind: 'thread' } }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'resync',
          resource: { kind: 'chat-space-tree', id: 7 },
        }),
      ),
    ).toBeNull()
  })

  it('rejects non-canonical UUID resource ids', () => {
    for (const id of [
      '', // 空
      'thread-1', // 非 UUID
      '11111111-2222-4333-8444-55555555555', // 长度不足
      '11111111-2222-4333-8444-5555555555555', // 长度超长
      '11111111-2222-4333-8444-55555555555G', // 非十六进制
      '11111111-2222-4333-8444-55555555555  ', // 空白
      '11111111-2222-4333-8444-55555555555\n', // 换行
    ]) {
      expect(
        decodeServerMessage(
          JSON.stringify({  type: 'resync', resource: { kind: 'thread', id } }),
        ),
      ).toBeNull()
    }
  })

  it('rejects non-canonical cursors', () => {
    const base = {  type: 'subscribed', resource: threadResource }
    for (const cursor of [0, 1, '01', '-1', '1.5', 'abc', '', ' 1', '1 ']) {
      expect(decodeServerMessage(JSON.stringify({ ...base, cursor }))).toBeNull()
    }
    // durable 事件的 cursor 必须 canonical 且与 data 值完全相等（缺失拒绝）。
    const event = {
      
      type: 'event',
      resource: threadResource,
      name: 'version',
      data: { version: '3' },
    }
    expect(decodeServerMessage(JSON.stringify({ ...event, cursor: 'abc' }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify(event))).toBeNull()
  })

  it('rejects event frames with unknown names and malformed data shapes', () => {
    const threadBase = {  type: 'event', resource: threadResource }
    expect(
      decodeServerMessage(JSON.stringify({ ...threadBase, name: 'snapshot', data: {} })),
    ).toEqual(invalidPayload(threadResource, 'thread', 'snapshot'))
    // version data 必须是精确单字段 {version}。
    expect(
      decodeServerMessage(
        JSON.stringify({
          ...threadBase,
          name: 'version',
          data: { version: '3', extra: true },
          cursor: '3',
        }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({ ...threadBase, name: 'version', data: {}, cursor: '3' }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({ ...threadBase, name: 'unknown_event', data: { version: '3' }, cursor: '3' }),
      ),
    ).toBeNull()
    // 目录版本必须为规范十进制。
    const directoryBase = {  type: 'event', resource: chatSpaceTreeResource }
    expect(
      decodeServerMessage(
        JSON.stringify({ ...directoryBase, name: 'snapshot', data: { groups: [], sessions: [], treeVersion: '01' }, cursor: '01' }),
      ),
    ).toEqual(invalidPayload(chatSpaceTreeResource, 'chat-space-tree', 'snapshot'))
    // realtime data 必须是 JSON 对象（字符串/数组/数字拒绝）。
    expect(
      decodeServerMessage(
        JSON.stringify({ ...threadBase, name: 'realtime', data: '{"type":"MODEL_DELTA"}' }),
      ),
    ).toEqual(invalidPayload(threadResource, 'thread', 'realtime'))
    expect(
      decodeServerMessage(JSON.stringify({ ...threadBase, name: 'realtime', data: [1, 2] })),
    ).toEqual(invalidPayload(threadResource, 'thread', 'realtime'))
    expect(
      decodeServerMessage(JSON.stringify({ ...threadBase, name: 'realtime', data: 7 })),
    ).toEqual(invalidPayload(threadResource, 'thread', 'realtime'))
  })

  it('rejects unknown or extra fields per frame type', () => {
    const subscribed = {
      
      type: 'subscribed',
      resource: threadResource,
      cursor: '1',
      extra: true,
    }
    expect(decodeServerMessage(JSON.stringify(subscribed))).toBeNull()
    const event = {
      
      type: 'event',
      resource: threadResource,
      name: 'version',
      data: { version: '1' },
      cursor: '1',
      extra: true,
    }
    expect(decodeServerMessage(JSON.stringify(event))).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({  type: 'resync', resource: threadResource, cursor: '1' }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'error',
          resource: threadResource,
          code: 'X',
          message: 'y',
          extra: true,
        }),
      ),
    ).toBeNull()
  })

  it('rejects resources with extra fields on every frame type', () => {
    const tainted = { kind: 'thread', id: THREAD_ID, extra: true }
    expect(
      decodeServerMessage(
        JSON.stringify({  type: 'subscribed', resource: tainted, cursor: '1' }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'event',
          resource: tainted,
          name: 'version',
          data: { version: '1' },
          cursor: '1',
        }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(JSON.stringify({  type: 'resync', resource: tainted })),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({  type: 'error', resource: tainted, code: 'X', message: 'y' }),
      ),
    ).toBeNull()
  })

  it('rejects cross-resource illegal names', () => {
    // chat-space-tree 上不允许 realtime
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'event',
          resource: chatSpaceTreeResource,
          name: 'realtime',
          data: { type: 'MODEL_DELTA' },
        }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'event',
          resource: chatSpaceResource,
          name: 'realtime',
          data: { type: 'MODEL_DELTA' },
        }),
      ),
    ).toBeNull()
  })

  it('rejects durable events with a missing or mismatched cursor', () => {
    const threadVersion = {
      
      type: 'event',
      resource: threadResource,
      name: 'version',
      data: { version: '3' },
    }
    const directoryVersion = {
      
      type: 'event',
      resource: chatSpaceTreeResource,
      name: 'version',
      data: { version: '3' },
    }
    // 缺失 cursor。
    expect(decodeServerMessage(JSON.stringify(threadVersion))).toBeNull()
    expect(decodeServerMessage(JSON.stringify(directoryVersion))).toBeNull()
    // cursor 与 data 值不相等（含非 canonical 表示与非字符串）。
    expect(decodeServerMessage(JSON.stringify({ ...threadVersion, cursor: '4' }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify({ ...directoryVersion, cursor: '4' }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify({ ...threadVersion, cursor: '03' }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify({ ...threadVersion, cursor: 3 }))).toBeNull()
  })

  it('rejects realtime events carrying a cursor', () => {
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'event',
          resource: threadResource,
          name: 'realtime',
          data: { type: 'MODEL_DELTA' },
          cursor: '3',
        }),
      ),
    ).toBeNull()
  })

  it('rejects unknown resources', () => {
    expect(
      decodeServerMessage(
        JSON.stringify({ type: 'event', resource: { kind: 'unknown' }, name: 'changed', data: {} }),
      ),
    ).toBeNull()
  })

  it('rejects malformed hint-resource frames', () => {
    // tree 必须携带 canonical id；提示型全局 resource 不得携带 id。
    expect(
      decodeServerMessage(
        JSON.stringify({  type: 'subscribed', resource: { kind: 'thread-tree' }, cursor: '0' }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({
          
          type: 'subscribed',
          resource: { kind: 'interactions', id: THREAD_ID },
          cursor: '0',
        }),
      ),
    ).toBeNull()
    // tree accepts snapshots only; environments carries no data and interactions requires a canonical root.
    const interactionsChanged = {
      
      type: 'event',
      resource: interactionsResource,
      name: 'changed',
      data: { rootThreadId: THREAD_ID },
    }
    expect(
      decodeServerMessage(JSON.stringify({ ...interactionsChanged, data: {} })),
    ).toEqual(invalidPayload(interactionsResource, 'interactions', 'changed'))
    expect(
      decodeServerMessage(
        JSON.stringify({ ...interactionsChanged, data: { rootThreadId: 'not-a-uuid' } }),
      ),
    ).toEqual(invalidPayload(interactionsResource, 'interactions', 'changed'))
    expect(
      decodeServerMessage(
        JSON.stringify({
          ...interactionsChanged,
          data: { rootThreadId: THREAD_ID, extra: true },
        }),
      ),
    ).toEqual(invalidPayload(interactionsResource, 'interactions', 'changed'))
    expect(
      decodeServerMessage(
        JSON.stringify({ ...interactionsChanged, cursor: '0' }),
      ),
    ).toBeNull()
    // thread-tree changed 的 data 缺少必需字段时不是合法 wire 消息。
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: treeResource, name: 'changed', data: {},
    }))).toBeNull()
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: { kind: 'thread-tree', id: THREAD_ID, extra: 1 }, name: 'snapshot', data: { nodes: [] },
    }))).toBeNull()
  })

  it('rejects error frames without code or message', () => {
    expect(
      decodeServerMessage(JSON.stringify({  type: 'error', code: 'X' })),
    ).toBeNull()
    expect(
      decodeServerMessage(JSON.stringify({  type: 'error', message: 'y' })),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({  type: 'error', code: '', message: 'y' }),
      ),
    ).toBeNull()
    expect(
      decodeServerMessage(
        JSON.stringify({  type: 'error', resource: threadResource, code: 'X', message: 7 }),
      ),
    ).toBeNull()
  })
})

describe('backend wire samples', () => {
  it('reports numeric Thread snapshot versions as scoped errors', () => {
    const data = threadSnapshot()
    // 匹配的数字 version 不能绕过校验（RegExp 会把数字强转为字符串）；
    // 但它是可定位资源的坏载荷：只让该 Thread 失效，不拖垮整条连接。
    for (const invalid of [
      { ...data, thread: { ...data.thread, version: 43 } },
    ]) {
      expect(decodeServerMessage(JSON.stringify({
        type: 'event', resource: threadResource, name: 'snapshot', data: invalid,
      }))).toEqual(invalidPayload(threadResource, 'thread', 'snapshot'))
    }
  })

  it('decodes the backend subscribed and snapshot frames', () => {
    const ack = `{"type":"subscribed","resource":{"kind":"thread","id":"${THREAD_ID}"},"cursor":"0"}`
    expect(decodeServerMessage(ack)).toEqual({
      type: 'subscribed', resource: { kind: 'thread', id: THREAD_ID }, cursor: '0',
    })
    const data = threadSnapshot()
    const event = JSON.stringify({
      type: 'event', resource: { kind: 'thread', id: THREAD_ID }, name: 'snapshot', data,
    })
    expect(decodeServerMessage(event)).toEqual({
      type: 'event', resource: { kind: 'thread', id: THREAD_ID }, name: 'snapshot', data,
    })
    expect(decodeServerMessage(JSON.stringify({
      type: 'event', resource: { kind: 'thread', id: THREAD_ID }, name: 'version',
      data: { version: '43' }, cursor: '43',
    }))).toBeNull()
  })

  it('decodes the backend thread realtime event frame (MODEL_DELTA object data)', () => {
    const raw =
      `{"type":"event","resource":{"kind":"thread","id":"${THREAD_ID}"},"name":"realtime","data":{"threadId":"${THREAD_ID}","subjectKind":"MODEL_INVOCATION","subjectId":"11111111-2222-4333-8444-555555555556","attempt":1,"sequence":2,"type":"MODEL_DELTA","payload":{"kind":"TEXT_DELTA","text":"hello"},"createdAt":"2026-01-01T00:00:00Z"}}`
    expect(decodeServerMessage(raw)).toEqual({
      type: 'event',
      resource: { kind: 'thread', id: THREAD_ID },
      name: 'realtime',
      data: {
        threadId: THREAD_ID,
        subjectKind: 'MODEL_INVOCATION',
        subjectId: '11111111-2222-4333-8444-555555555556',
        attempt: 1,
        sequence: 2,
        type: 'MODEL_DELTA',
        payload: { kind: 'TEXT_DELTA', text: 'hello' },
        createdAt: '2026-01-01T00:00:00Z',
      },
    })
  })

  it('decodes the backend resync frame', () => {
    const raw =
      `{"type":"resync","resource":{"kind":"chat-space-tree","id":"${THREAD_ID}"}}`
    expect(decodeServerMessage(raw)).toEqual({
      type: 'resync',
      resource: { kind: 'chat-space-tree', id: THREAD_ID },
    })
  })

  it('decodes the backend execution-tree acknowledgement and hint-resource frames', () => {
    const cursor = 'a'.repeat(64)
    expect(
      decodeServerMessage(
        `{"type":"subscribed","resource":{"kind":"thread-tree","id":"${THREAD_ID}"},"cursor":"${cursor}"}`,
      ),
    ).toEqual({ type: 'subscribed', resource: { kind: 'thread-tree', id: THREAD_ID }, cursor })
    // 未定义的资源名不被客户端接受。
    expect(decodeServerMessage(
      `{"type":"event","resource":{"kind":"tree","id":"${THREAD_ID}"},"name":"changed","data":{}}`,
    )).toBeNull()
    expect(
      decodeServerMessage(
        `{"type":"event","resource":{"kind":"interactions"},"name":"changed","data":{"rootThreadId":"${THREAD_ID}"}}`,
      ),
    ).toEqual({
      type: 'event',
      resource: { kind: 'interactions' },
      name: 'changed',
      data: { rootThreadId: THREAD_ID },
    })
    expect(
      decodeServerMessage(
        `{"type":"event","resource":{"kind":"environments"},"name":"changed","data":{}}`,
      ),
    ).toEqual({ type: 'event', resource: { kind: 'environments' }, name: 'changed', data: {} })
  })

  it('decodes the backend error frames (with and without resource)', () => {
    expect(
      decodeServerMessage(
        `{"type":"error","resource":{"kind":"thread","id":"${THREAD_ID}"},"code":"THREAD_SNAPSHOT_FAILED","message":"boom"}`,
      ),
    ).toEqual({
      type: 'error',
      resource: { kind: 'thread', id: THREAD_ID },
      code: 'THREAD_SNAPSHOT_FAILED',
      message: 'boom',
    })
    expect(
      decodeServerMessage(`{"type":"error","code":"INTERNAL","message":"boom"}`),
    ).toEqual({ type: 'error', code: 'INTERNAL', message: 'boom' })
  })
})

describe('compaction coordination boundary protocol', () => {
  const COMPACTION_START_ID = '22222222-2222-4222-8222-222222222221'
  const COMPACTION_END_ID = '22222222-2222-4222-8222-222222222222'
  const CONTROL_ID = '22222222-2222-4222-8222-222222222223'
  const frame = (entries: unknown[]) => ({
    type: 'event', resource: threadResource, name: 'snapshot',
    data: {
      ...threadSnapshot(),
      entries: entries.map((entry, index) => ({
        sessionId: SESSION_ID, parentEntryId: index === 0 ? null : COMPACTION_START_ID,
        createdAt: 1, usageCost: null, ...(entry as Record<string, unknown>),
      })),
    },
  })
  const compactionStart = (payload: Record<string, unknown>) => ({
    entryId: COMPACTION_START_ID, entryType: 'COMPACTION_START',
    payload: {
      compaction: {
        mode: 'SUMMARY', trigger: 'USER_REQUEST', cutEntryId: HEAD_ID,
        childThreadId: null, joinInvocationId: null,
      },
      controlId: CONTROL_ID,
      ...payload,
    },
  })
  const compactionEnd = (payload: Record<string, unknown>) => ({
    entryId: COMPACTION_END_ID, entryType: 'COMPACTION_END',
    payload: { compactionStartEntryId: COMPACTION_START_ID, outcome: 'COMPLETED', continueModel: true, reason: null, ...payload },
  })

  it('accepts COMPACTION_START / COMPACTION_END with top-level controlId and no identity', () => {
    const message = frame([compactionStart({}), compactionEnd({})])
    expect(decodeServerMessage(JSON.stringify(message))).toEqual(message)
  })

  it('rejects private identity, legacy TURN_START compaction fields and legacy close references', () => {
    const rejected = [
      frame([compactionStart({ identity: { turnId: CONTROL_ID } }), compactionEnd({})]),
      frame([compactionEnd({ compactionStartEntryId: undefined, turnStartEntryId: COMPACTION_START_ID })]),
      frame([{
        entryId: HEAD_ID, entryType: 'TURN_START', reason: undefined,
        payload: { reason: 'COMPACTION', compaction: { cutEntryId: HEAD_ID } },
      }]),
      frame([{
        entryId: HEAD_ID, entryType: 'TURN_START',
        payload: { reason: 'INPUT', compaction: { cutEntryId: HEAD_ID } },
      }]),
      frame([{
        entryId: HEAD_ID, entryType: 'TURN_START',
        payload: { reason: 'INPUT', identity: { turnId: CONTROL_ID } },
      }]),
    ]
    for (const message of rejected) {
      expect(decodeServerMessage(JSON.stringify(message))).toEqual(
        invalidPayload(threadResource, 'thread', 'snapshot'),
      )
    }
  })
})
