import { useEffect, useRef } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { harnessService } from '@/shared/api/harness-service'
import { queryKeys } from '@/shared/lib/query-keys'
import type { CommandCompactionState } from '@/features/thread/runtime/thread-panel/thread-commands'

/**
 * 压缩命令行情的可用性投影：未绑定或非执行根 Thread 时不提供状态，查询关闭时不额外请求。
 *
 * <p>错误与「尚未返回」是两种不同的可用性：前者让命令面板呈现失败态，后者呈现检查中。
 */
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
  const queryClient = useQueryClient()
  const active = bound && isRoot && Boolean(boundThreadId)
  const lastRevisionRef = useRef<string | undefined>(snapshotRevision)

  useEffect(() => {
    if (!active || snapshotRevision === lastRevisionRef.current) {
      lastRevisionRef.current = snapshotRevision
      return
    }
    lastRevisionRef.current = snapshotRevision
    void queryClient.invalidateQueries({
      queryKey: queryKeys.threads.compactionAvailability(boundThreadId),
      exact: true,
    })
  }, [active, boundThreadId, queryClient, snapshotRevision])

  const query = useQuery({
    queryKey: queryKeys.threads.compactionAvailability(boundThreadId),
    queryFn: ({ signal }) => harnessService.getCompactionAvailability(boundThreadId, { signal }),
    enabled: enabled && active,
  })

  if (!active) {
    return null
  }
  if (query.isError) {
    return { status: 'failed' }
  }
  if (query.data) {
    return { status: 'ready', availability: query.data }
  }
  return { status: 'checking' }
}
