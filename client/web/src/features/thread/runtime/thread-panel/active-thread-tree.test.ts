import { describe, expect, it } from 'vitest'
import type { TurnEndOutcome } from '@/shared/api/generated/contracts'
import {
  projectThreadTree,
  threadTreeOutcome,
  type ActiveThreadTreeNode,
} from '@/features/thread/runtime/thread-panel/active-thread-tree'

/** 活跃树只保留非 IDLE 节点及其祖先；根节点自身永不出行。 */
function activeRows(nodes: ActiveThreadTreeNode[]) {
  return projectThreadTree(nodes).rows
}

function node(
  threadId: string,
  parentThreadId: string | null,
  overrides: Partial<ActiveThreadTreeNode> = {},
): ActiveThreadTreeNode {
  return {
    threadId,
    headEntryId: `${threadId}-head`,
    version: '1',
    currentActorId: null,
    kind: parentThreadId == null ? 'USER' : 'SUBAGENT',
    parentThreadId,
    name: threadId,
    agentId: 'agent-1',
    agentName: 'assistant',
    driver: 'builtin',
    execution: {
      driver: 'builtin',
      settings: { modelId: '11111111-1111-4111-8111-111111111111', variant: 'default' },
      modelName: 'm',
    },
    modelName: 'm',
    variant: 'default',
    status: 'IDLE',
    executionControl: 'RUNNABLE',
    turnCount: 1,
    toolCallCount: 0,
    outcome: null,
    updatedAt: 1774958400000,
    ...overrides,
  }
}

describe('projectThreadTree rows', () => {
  it('deduplicates identical resumed records but keeps distinct active executions with the same name', () => {
    const a = node('a', 'root', { name: 'main', agentName: 'Explorer', status: 'RUNNING' })
    const b = { ...a, threadId: 'b', parentThreadId: 'a' }
    expect(activeRows([node('root', null), a, { ...a }, b]).map((row) => row.node.threadId)).toEqual(['a', 'b'])
    expect(projectThreadTree([]).root).toBeNull()
  })

  it('never exposes COMPACTION branches in the execution tree', () => {
    // 压缩分支只从压缩卡进入；即便树响应意外带上它，也不得出现在活跃树中。
    const tree = projectThreadTree([
      node('root', null),
      node('worker', 'root', { status: 'RUNNING' }),
      node('compaction', 'root', { kind: 'COMPACTION', status: 'RUNNING' }),
    ])
    expect(tree.nodesById.has('compaction')).toBe(false)
    expect(tree.rows.map((row) => row.node.threadId)).toEqual(['worker'])
  })

  it('sorts each sibling group by active status, time and ID, retaining real connectors', () => {
    const tree = projectThreadTree([
      node('root', null), node('old', 'root', { updatedAt: 0 }),
      node('z', 'root', { updatedAt: 1775001600000, status: 'RUNNING' }),
      node('a', 'root', { updatedAt: 1775001600000 }),
      node('active', 'root', { status: 'RUNNING' }),
      node('grand', 'active', { status: 'WAITING' }),
      node('nested', 'a', { status: 'WAITING' }),
    ])
    expect(tree.rows.map((row) => row.node.threadId)).toEqual(['z', 'active', 'grand', 'a', 'nested'])
    expect(tree.rows[2]).toMatchObject({ depth: 1, ancestorContinues: [true], isLast: true })
    expect(tree.rows[3]?.isLast).toBe(true)
    expect(tree.rows[4]?.ancestorContinues).toEqual([false])
    expect(() => projectThreadTree([node('root', null, { updatedAt: Number.NaN })])).toThrow(/updatedAt/)
    expect(() => projectThreadTree([node('root', null), node('x', 'y'), node('y', 'x')])).toThrow(/cycle/)
    expect(() => projectThreadTree([node('root', null), node('other', null)])).toThrow(/root/)
  })

  it('orders epoch milliseconds including sub-second differences', () => {
    const tree = projectThreadTree([
      node('root', null), node('a-older', 'root', { updatedAt: 1774958400000, status: 'RUNNING' }),
      node('z-newer', 'root', { updatedAt: 1774958400125, status: 'RUNNING' }),
    ])
    expect(tree.rows.map((row) => row.node.threadId)).toEqual(['z-newer', 'a-older'])
  })

  it.each([undefined, null, NaN, Infinity, -Infinity, [2026, 4, 1], '', 'invalid'])(
    'rejects missing or invalid Instant updatedAt %j', (updatedAt) => {
      // 模拟未经 TypeScript 校验的 HTTP 响应。
      const invalid = { ...node('root', null), updatedAt } as unknown as ActiveThreadTreeNode
      expect(() => projectThreadTree([invalid])).toThrow(/updatedAt/)
    },
  )
  it('keeps active (non-IDLE) nodes with their idle ancestors, rooted at the execution root children', () => {
    const rows = activeRows([
      node('root', null),
      node('a', 'root', { status: 'RUNNING' }),
      node('b', 'a'),
      node('c', 'b', { status: 'WAITING' }),
      node('idle', 'root'),
    ])

    expect(rows.map((row) => [row.node.threadId, row.depth])).toEqual([
      ['a', 0],
      ['b', 1],
      ['c', 2],
    ])
    // 祖先保持如实空闲状态，活跃数量由调用方按 status !== 'IDLE' 统计。
    expect(rows.find((row) => row.node.threadId === 'b')?.node.status).toBe('IDLE')
  })

  it('does not emit the root itself and hides everything when no descendant is active', () => {
    expect(activeRows([node('root', null)])).toEqual([])
    expect(activeRows([
      node('root', null, { status: 'RUNNING' }),
      node('a', 'root'),
    ])).toEqual([])
  })

  it('keeps sibling order stable and independent of input order', () => {
    const rows = activeRows([
      node('root', null),
      node('b', 'root', { status: 'RUNNING' }),
      node('a', 'root', { status: 'RUNNING' }),
      node('c', 'root', { status: 'RUNNING' }),
    ])
    expect(rows.map((row) => row.node.threadId)).toEqual(['a', 'b', 'c'])
  })

  it('preserves deep ancestor chains for nested active subagents', () => {
    const rows = activeRows([
      node('root', null),
      node('a', 'root'),
      node('b', 'a'),
      node('c', 'b'),
      node('d', 'c', { status: 'WAITING' }),
    ])
    expect(rows.map((row) => [row.node.threadId, row.depth])).toEqual([
      ['a', 0],
      ['b', 1],
      ['c', 2],
      ['d', 3],
    ])
  })

  it('treats STOPPED orthogonally as executionControl and not as a fourth activity', () => {
    // STOPPED 是 executionControl：如果节点 status 为 IDLE 且无活跃后代，不进入活跃树
    expect(activeRows([
      node('root', null),
      node('idle-stopped', 'root', { status: 'IDLE', executionControl: 'STOPPED' }),
    ])).toEqual([])

    // 如果节点 status 为 RUNNING，即使 executionControl 为 STOPPED，仍保留在活跃树
    const rows = activeRows([
      node('root', null),
      node('running-stopped', 'root', { status: 'RUNNING', executionControl: 'STOPPED' }),
    ])
    expect(rows).toHaveLength(1)
    expect(rows[0]!.node.threadId).toBe('running-stopped')
    expect(rows[0]!.node.status).toBe('RUNNING')
    expect(rows[0]!.node.executionControl).toBe('STOPPED')
  })

  it('rejects malformed trees instead of fabricating rows', () => {
    expect(() => activeRows([
      node('root', null),
      node('root', null, { status: 'RUNNING' }),
    ])).toThrow(/duplicate/)
    expect(() => activeRows([
      node('a', 'missing', { status: 'RUNNING' }),
    ])).toThrow(/root/)
    expect(() => activeRows([
      node('root', null),
      node('orphan', 'ghost', { status: 'RUNNING' }),
    ])).toThrow(/parent/)
  })

  it('uses agentId rather than agentName in tree conflict signatures', () => {
    const root = node('root', null)
    const worker = node('worker', 'root', { status: 'RUNNING', agentId: 'agent-1', agentName: 'Agent' })
    expect(() => projectThreadTree([root, worker, { ...worker, agentName: 'Renamed' }])).not.toThrow()
    expect(() => projectThreadTree([root, worker, { ...worker, agentId: 'agent-2' }])).toThrow(/conflicting duplicate/)
  })

  it('only reports terminal outcomes for idle finished turns and suppresses COMPLETED on non-IDLE', () => {
    expect(threadTreeOutcome(node('a', 'root', { status: 'IDLE', outcome: 'COMPLETED' }))).toBe('COMPLETED')
    expect(threadTreeOutcome(node('a', 'root', { status: 'RUNNING', outcome: 'COMPLETED' }))).toBeNull()
    expect(threadTreeOutcome(node('a', 'root', { status: 'WAITING', outcome: 'COMPLETED' }))).toBeNull()
    expect(threadTreeOutcome(node('a', 'root', { status: 'IDLE', outcome: 'UNKNOWN' as TurnEndOutcome }))).toBeNull()
  })
})
