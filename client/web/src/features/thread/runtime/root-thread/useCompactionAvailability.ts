import { useQuery } from '@tanstack/react-query'
import { harnessService } from '@/shared/api/harness-service'
import { queryKeys } from '@/shared/lib/query-keys'
import type { CommandCompactionState } from '@/features/thread/runtime/thread-panel/thread-commands'

/** 压缩可用性只适用于查询时的快照，不沿用到其他 head 或执行状态。 */
export function useCompactionAvailability({
  bound,
  isRoot,
  boundThreadId,
  enabled,
  snapshotRevision,
}: {
  /** 当前目标是否为已绑定 Thread；草稿目标没有可查询的 Thread。 */
  bound: boolean
  /** 仅允许执行根查询并暴露手动压缩。 */
  isRoot: boolean
  boundThreadId: string
  /** 由宿主启用，不依赖输入内容或命令选择。 */
  enabled: boolean
  /** 快照核心标识（version/head/status）变化时刷新可用性。 */
  snapshotRevision?: string
}): CommandCompactionState | null {
  const active = enabled && bound && isRoot && Boolean(boundThreadId) && snapshotRevision != null
  const query = useQuery({
    queryKey: [...queryKeys.threads.compactionAvailability(boundThreadId), snapshotRevision],
    queryFn: ({ signal }) => harnessService.getCompactionAvailability(boundThreadId, { signal }),
    enabled: active,
  })

  if (!active) {
    return null
  }
  if (query.fetchStatus !== 'idle') {
    return { status: 'checking' }
  }
  if (query.isError) {
    return { status: 'failed' }
  }
  if (query.data) {
    return { status: 'ready', availability: query.data }
  }
  return { status: 'checking' }
}
