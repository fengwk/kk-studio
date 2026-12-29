import type { ApplicationEventServerMessage } from '@/platform/app-events/protocol'
import type { HarnessThreadTreeNodeDTO } from '@/shared/api/generated/contracts'

interface TreeProjection {
  cursor: string
  nodes: HarnessThreadTreeNodeDTO[]
}

/** 树订阅的恢复与投影状态；跨重连保留 projection 供 afterTreeCursor 续接，仅复位 recovering。 */
export interface TreeRecoveryState {
  projection: TreeProjection | null
  recovering: boolean
}

export type TreeMessageEffect =
  | { type: 'forward' }
  | { type: 'suppress' }
  | { type: 'project'; projection: TreeProjection }

export function createTreeRecoveryState(): TreeRecoveryState {
  return { projection: null, recovering: false }
}

/** 新物理连接开始：清理在途恢复标记，保留本地投影游标供增量续接。 */
export function resetTreeRecoveryOnConnect(state: TreeRecoveryState): void {
  state.recovering = false
}

/** ChatSpace 树重启为无游标全新基线；已在恢复中时不重复重启。 */
export function startTreeRestart(state: TreeRecoveryState): boolean {
  if (state.recovering) {
    return false
  }
  state.recovering = true
  return true
}

export function chatSpaceResumeVersion(
  state: TreeRecoveryState,
  candidate: string | undefined,
): string | undefined {
  if (state.recovering || candidate == null || !/^(0|[1-9][0-9]*)$/.test(candidate)) {
    return undefined
  }
  return candidate
}

/**
 * 执行树 / ChatSpace 树消息的状态转换。requestRefresh 返回 wire 发送是否成功，同步写入在途标记，
 * 发送失败或拒绝（error）不会留下卡死的恢复状态。
 */
export function reduceTreeMessage(
  state: TreeRecoveryState,
  message: Extract<ApplicationEventServerMessage, { type: 'event' | 'resync' | 'snapshot-ref' | 'error' }>,
  requestRefresh: () => boolean,
): TreeMessageEffect {
  if (message.type === 'error') {
    state.recovering = false
    return { type: 'forward' }
  }
  if (message.type === 'snapshot-ref') {
    state.projection = null
    state.recovering = false
    return { type: 'forward' }
  }
  if (message.type === 'resync') {
    if (message.resource.kind !== 'thread-tree') {
      state.recovering = false
      return { type: 'forward' }
    }
    if (!state.recovering) {
      state.recovering = requestRefresh()
    }
    return { type: 'suppress' }
  }
  if (message.resource.kind === 'chat-space-tree') {
    if (message.name === 'snapshot') {
      state.recovering = false
    }
    return { type: 'forward' }
  }
  if (
    message.resource.kind !== 'thread-tree'
    || (message.name !== 'snapshot' && message.name !== 'delta')
    || !('nodes' in message.data)
    || !('cursor' in message)
  ) {
    return { type: 'forward' }
  }
  if (message.name === 'snapshot') {
    state.projection = { nodes: message.data.nodes, cursor: message.cursor }
    state.recovering = false
    return { type: 'project', projection: state.projection }
  }
  const base = state.projection
  if (base == null || base.cursor !== message.data.fromCursor) {
    if (!state.recovering) {
      state.recovering = requestRefresh()
    }
    return { type: 'suppress' }
  }
  const nodes = new Map(base.nodes.map((node) => [node.threadId, node]))
  for (const id of message.data.removedThreadIds) {
    nodes.delete(id)
  }
  for (const node of message.data.nodes) {
    nodes.set(node.threadId, node)
  }
  state.projection = { nodes: [...nodes.values()], cursor: message.cursor }
  return { type: 'project', projection: state.projection }
}
