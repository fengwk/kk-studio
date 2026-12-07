import { request } from '@/shared/api/client'
import type { EnvironmentIdeManagedWindowDTO } from '@/shared/api/generated/contracts'
import { isRecord } from '@/shared/lib/value'
import { IdeProtocolError } from '@/features/environment/ide/ide-contract'
import type { IdeViewState } from '@/features/environment/ide/ide-view-state'

export type InventoryViewOwnership = 'current-tab' | 'other-tab'

export interface ClassifiedInventoryView {
  item: EnvironmentIdeManagedWindowDTO
  ownership: InventoryViewOwnership
  localView?: IdeViewState
  canRetry: boolean
  canResume: boolean
  canNormalClose: boolean
  isClosing: boolean
}

function parseInventoryItem(raw: unknown): EnvironmentIdeManagedWindowDTO {
  if (!isRecord(raw)) {
    throw new IdeProtocolError('Invalid IDE views inventory item')
  }
  const { viewId, directoryName, state, releaseDeferred } = raw
  if (
    typeof viewId !== 'string'
    || viewId.trim().length === 0
    || (directoryName !== undefined && directoryName !== null && typeof directoryName !== 'string')
    || (state !== 'OPEN' && state !== 'CLOSING')
    || typeof releaseDeferred !== 'boolean'
  ) {
    throw new IdeProtocolError('Invalid IDE views inventory item')
  }
  const normalizedDirectory =
    typeof directoryName === 'string' && directoryName.trim().length > 0
      ? directoryName
      : null
  return {
    viewId,
    directoryName: normalizedDirectory,
    state,
    releaseDeferred,
  }
}

export function parseEnvironmentIdeInventoryViews(
  payload: unknown,
): EnvironmentIdeManagedWindowDTO[] {
  if (!Array.isArray(payload)) {
    throw new IdeProtocolError('Invalid IDE views inventory response')
  }
  return payload.map(parseInventoryItem)
}

/** 仅在用户主动打开或手动刷新时读取某环境下的当前账号 IDE 窗口清单。 */
export async function listEnvironmentIdeViews(
  environmentId: string,
  signal?: AbortSignal,
): Promise<EnvironmentIdeManagedWindowDTO[]> {
  const payload = await request('GET /api/ide/environments/{environmentId}/views', {
    path: { environmentId },
  }, { signal })
  return parseEnvironmentIdeInventoryViews(payload)
}

/**
 * 依据当前标签页的权威本地视图表区分归属与可执行动作：
 * - 无本地绑定证明（含 detached / gone / 其他环境）视为其他标签页，只展示并提示回到原标签页操作；
 * - 当前标签页视图仅复用既有重试/恢复/正常关闭边界，绝不伪造连接证明或创建替代窗口。
 */
export function classifyInventoryView(
  item: EnvironmentIdeManagedWindowDTO,
  environmentId: string,
  localViews: Readonly<Record<string, IdeViewState>>,
): ClassifiedInventoryView {
  const candidate = localViews[item.viewId]
  const isCurrentTab =
    candidate != null
    && candidate.environmentId === environmentId
    && candidate.status !== 'detached'
    && candidate.status !== 'gone'

  if (!isCurrentTab) {
    return {
      item,
      ownership: 'other-tab',
      canRetry: false,
      canResume: false,
      canNormalClose: false,
      isClosing: item.state === 'CLOSING',
    }
  }

  const isClosing = item.state === 'CLOSING' || Boolean(candidate.closeInFlight)
  const canRetry =
    !isClosing
    && (candidate.status === 'error' || candidate.status === 'waiting-ready')
  const canResume = !isClosing
  const canNormalClose =
    item.state === 'OPEN'
    && candidate.status !== 'waiting-release'
    && candidate.bindingEpoch != null
    && candidate.daemonInstanceId != null
    && candidate.status !== 'binding'
    && candidate.status !== 'reconciling'

  return {
    item,
    ownership: 'current-tab',
    localView: candidate,
    canRetry,
    canResume,
    canNormalClose,
    isClosing,
  }
}
