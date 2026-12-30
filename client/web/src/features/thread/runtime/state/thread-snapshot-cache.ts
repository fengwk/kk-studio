import type { QueryClient } from '@tanstack/react-query'
import type { ApplicationEventManager } from '@/platform/app-events/manager'
import type {
  HarnessSessionEntryDTO,
  HarnessThreadSnapshotDTO,
} from '@/shared/api/generated/contracts'
import { harnessService } from '@/shared/api/harness-service'
import { compareDecimal } from '@/shared/lib/decimal'
import { queryKeys } from '@/shared/lib/query-keys'

// Keep the rejection as long as the retained snapshot query, without changing its facts.
const unavailableQueries = new WeakSet<object>()

export function isThreadSnapshotUnavailable(query: object): boolean {
  return unavailableQueries.has(query)
}

export function markThreadSnapshotUnavailable(queryClient: QueryClient, threadId: string): void {
  const query = queryClient.getQueryCache().find({ queryKey: queryKeys.threads.snapshot(threadId), exact: true })
  if (query != null) {
    unavailableQueries.add(query)
  }
}

const liveEpochs = new WeakMap<QueryClient, Map<string, number>>()
const wireRefreshEpochs = new WeakMap<QueryClient, Map<string, number>>()

export function getThreadWireRefreshEpoch(queryClient: QueryClient, threadId: string): number {
  return wireRefreshEpochs.get(queryClient)?.get(threadId) ?? 0
}

export function getThreadSnapshotEpoch(queryClient: QueryClient, threadId: string): number {
  return liveEpochs.get(queryClient)?.get(threadId) ?? 0
}

export function requestThreadSnapshotRefresh(
  queryClient: QueryClient,
  manager: ApplicationEventManager,
  threadId: string,
): Promise<void> {
  const query = queryClient.getQueryCache().find({ queryKey: queryKeys.threads.snapshot(threadId), exact: true })
  if (query != null && isThreadSnapshotUnavailable(query)) {
    return Promise.resolve()
  }
  if (manager.requestThreadRefresh({ kind: 'thread', id: threadId })) {
    let epochs = wireRefreshEpochs.get(queryClient)
    if (epochs == null) {
      epochs = new Map()
      wireRefreshEpochs.set(queryClient, epochs)
    }
    epochs.set(threadId, (epochs.get(threadId) ?? 0) + 1)
  }
  return queryClient.invalidateQueries({
    queryKey: queryKeys.threads.snapshot(threadId),
    exact: true,
    refetchType: 'none',
  }).then(() => undefined)
}

export function advanceThreadSnapshotEpoch(queryClient: QueryClient, threadId: string): void {
  let epochs = liveEpochs.get(queryClient)
  if (epochs == null) {
    epochs = new Map()
    liveEpochs.set(queryClient, epochs)
  }
  epochs.set(threadId, (epochs.get(threadId) ?? 0) + 1)
}

/**
 * 仅当缓存首尾完整且末 Entry 确为当前 head 时才提供游标：
 * - cached 存在且 threadId 匹配；
 * - cached.baseEntryId 为 null（首完整）；
 * - cached.entries 至少有一个条目；
 * - entries 末尾的 entryId 严格等于 cached.thread.headEntryId（末 Entry 确为当前 head）；
 * 任意条件不满足则返回 undefined，只能走全量读取。
 */
export function getSnapshotCursor(
  cached: HarnessThreadSnapshotDTO | undefined,
  threadId: string,
): string | undefined {
  if (!cached || cached.thread.threadId !== threadId) {
    return undefined
  }
  if (cached.baseEntryId !== null) {
    return undefined
  }
  const entries = cached.entries
  if (entries.length === 0) {
    return undefined
  }
  const lastEntry = entries[entries.length - 1]
  if (lastEntry.entryId !== cached.thread.headEntryId) {
    return undefined
  }
  return cached.thread.headEntryId
}

/**
 * Snapshot 缓存合并纯函数：
 * - incoming 是全量快照（baseEntryId === null）：
 *   - 若当前缓存 thread.version 更新，保留当前缓存；
 *   - 否则替换，归一 baseEntryId 为 null。
 * - incoming 是增量快照（baseEntryId !== null）：
 *   - 若当前缓存不存在、Thread 不匹配或 base 不在当前链上，返回 undefined（表示缺基线，绝不存为完整快照）；
 *   - 若当前缓存 thread.version 更新，保留当前缓存；
 *   - 否则保留到 base 的 prefix 再接 delta，按 id 幂等合并，归一 baseEntryId 为 null；
 *   - empty delta 仍更新所有当前 metadata，同 thread.version 新 checkpoint 不能跳过。
 */
export function mergeThreadSnapshotCache(
  cached: HarnessThreadSnapshotDTO | undefined,
  incoming: HarnessThreadSnapshotDTO,
): HarnessThreadSnapshotDTO | undefined {
  // 增量快照永远不能在没有有效基线时被当作完整快照
  if (incoming.baseEntryId !== null) {
    if (!cached || cached.thread.threadId !== incoming.thread.threadId || cached.baseEntryId !== null) {
      return undefined
    }

    const versionComparison = compareDecimal(cached.thread.version, incoming.thread.version)
    if (versionComparison > 0) {
      return cached
    }

    const baseIndex = cached.entries.findIndex((e) => e.entryId === incoming.baseEntryId)
    if (baseIndex === -1) {
      return undefined
    }

    if (incoming.entries.length === 0 && baseIndex === cached.entries.length - 1) {
      return {
        ...incoming,
        baseEntryId: null,
        entries: cached.entries,
      }
    }

    const prefix = cached.entries.slice(0, baseIndex + 1)
    const seenIds = new Set(prefix.map((e) => e.entryId))
    const deltaEntries: HarnessSessionEntryDTO[] = []
    for (const entry of incoming.entries) {
      if (!seenIds.has(entry.entryId)) {
        seenIds.add(entry.entryId)
        deltaEntries.push(entry)
      }
    }

    return {
      ...incoming,
      baseEntryId: null,
      entries: [...prefix, ...deltaEntries],
    }
  }

  // 全量快照（baseEntryId === null）
  if (cached && cached.thread.threadId === incoming.thread.threadId) {
    const versionComparison = compareDecimal(cached.thread.version, incoming.thread.version)
    if (versionComparison > 0) {
      return cached
    }
  }

  return {
    ...incoming,
    baseEntryId: null,
  }
}

interface FetchThreadSnapshotOptions {
  signal?: AbortSignal
}

/**
 * 唯一的 snapshot query 执行器：
 * - 从完整缓存真实 head 请求 cursor；
 * - 响应到达时必须重新读取当时的当前缓存合并，不得用请求前捕获的副本；
 * - 缺基线时恰好再读一次 full，网络或 HTTP 异常绝不吞成 full fallback；
 * - 只返回结果，不在 queryFn 内调用 setQueryData（由 TanStack 写入返回值）。
 */
export async function fetchThreadSnapshot(
  queryClient: QueryClient,
  threadId: string,
  options?: FetchThreadSnapshotOptions,
): Promise<HarnessThreadSnapshotDTO> {
  const initialEpoch = getThreadSnapshotEpoch(queryClient, threadId)
  const initialCached = queryClient.getQueryData<HarnessThreadSnapshotDTO>(
    queryKeys.threads.snapshot(threadId),
  )
  const cursor = getSnapshotCursor(initialCached, threadId)

  if (cursor != null) {
    const incoming = await harnessService.getThreadSnapshot(threadId, {
      afterEntryId: cursor,
      signal: options?.signal,
    })
    const currentCached = queryClient.getQueryData<HarnessThreadSnapshotDTO>(
      queryKeys.threads.snapshot(threadId),
    )
    if (getThreadSnapshotEpoch(queryClient, threadId) !== initialEpoch && currentCached != null) {
      return currentCached
    }
    const merged = mergeThreadSnapshotCache(currentCached, incoming)
    if (merged !== undefined) {
      return merged
    }
  }

  // 无 cursor 或 delta 缺基线：恰好再发起一次 full 读取
  const fullIncoming = await harnessService.getThreadSnapshot(threadId, {
    signal: options?.signal,
  })
  const currentCached = queryClient.getQueryData<HarnessThreadSnapshotDTO>(
    queryKeys.threads.snapshot(threadId),
  )
  if (getThreadSnapshotEpoch(queryClient, threadId) !== initialEpoch && currentCached != null) {
    return currentCached
  }
  const mergedFull = fullIncoming.baseEntryId === null
    ? mergeThreadSnapshotCache(currentCached, fullIncoming)
    : undefined
  if (mergedFull == null) {
    throw new Error('The Thread snapshot response did not contain a complete baseline')
  }
  return mergedFull
}
