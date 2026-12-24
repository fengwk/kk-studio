import { useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { harnessService } from '@/shared/api/harness-service'
import { queryKeys } from '@/shared/lib/query-keys'
import type { ThreadRequestSummaryData } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import type {
  HarnessProviderRequestPreviewDTO,
  HarnessRequestSummaryDTO,
} from '@/shared/api/generated/contracts'

/**
 * 仅在 Debug 视图启用。请求摘要只取决于线程历史；查询身份由线程 ID（query key）、版本、head
 * 与当前活动调用身份构成，不依赖目录事实或界面草稿选择。
 *
 * <p>它绝不依赖 `working` 的一次 true/false：连续 model -> tool -> 下一 model 期间 `working`
 * 一直为 true，但活动调用身份已经改变，旧摘要必须随新的调用身份换成新的读取，不能残留。
 * 身份变化即更换读取，迟到的旧请求响应只会落在旧身份上，绝不覆盖当前查看；加载 / 读取错误独立呈现，
 * 不被吞成空态。
 */
export function useRequestSummary(threadId: string, enabled: boolean, revision: string) {
  const active = Boolean(threadId) && enabled
  const query = useQuery<HarnessRequestSummaryDTO>({
    queryKey: [...queryKeys.threads.requestSummary(threadId), revision],
    queryFn: () => harnessService.getRequestSummary(threadId),
    enabled: active,
    staleTime: 0,
    gcTime: 0,
  })

  const summary: ThreadRequestSummaryData | null = active ? query.data ?? null : null
  return {
    summary,
    loading: active && query.isLoading,
    error: query.error,
    refetch: query.refetch,
  }
}

/**
 * 选中历史 Entry 时按需拉取其 provider request 重放预览。
 *
 * <p>只有显式 `request(entryId)` 才会发 GET；重复选择同一条目也会重新拉取一次（不复用
 * `staleTime: Infinity` 的永久缓存），确保当前目录 / Provider 配置的变化能被重新读取。
 * 每次 request 都用新的读取身份，因此迟到的旧结果只会落在自己的身份上，不会替换当前查看。
 *
 * <p>`identityKey`（session + viewKey）变化即丢弃旧选择；`dismiss()` 清空后不残留历史 JSON。
 * 这是纯读取：不触发 transport、不消费附件、不入队命令、不改游标、不持久化。
 */
export function useHistoricalRequestPreview(
  sessionId: string | null | undefined,
  identityKey: string,
) {
  const activeSession = sessionId ?? null
  const identity = `${activeSession ?? ''}|${identityKey}`
  const [selection, setSelection] = useState<{ entryId: string; token: number } | null>(null)
  const nextTokenRef = useRef(0)

  // 来源身份围栏：切换 Session/viewKey/条目时先作废旧选择，绝不把旧目标的预览带到新身份。
  const [lastIdentity, setLastIdentity] = useState(identity)
  if (lastIdentity !== identity) {
    setLastIdentity(identity)
    if (selection != null) {
      setSelection(null)
    }
  }

  const entryId = selection?.entryId ?? null
  const enabled = Boolean(activeSession) && lastIdentity === identity && selection != null
  const query = useQuery<HarnessProviderRequestPreviewDTO>({
    queryKey: [
      ...queryKeys.sessions.historicalRequestPreview(activeSession ?? '', entryId ?? ''),
      identityKey,
      selection?.token ?? 0,
    ],
    queryFn: () => harnessService.previewHistoricalRequest(activeSession as string, entryId as string),
    enabled,
    staleTime: 0,
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    retry: false,
  })

  return {
    /** 请求某个历史 Entry 的调用前请求前缀；再次操作同一条目也会重新拉取。 */
    request: (target: string) => {
      nextTokenRef.current += 1
      setSelection({ entryId: target, token: nextTokenRef.current })
    },
    dismiss: () => setSelection(null),
    entryId,
    preview: enabled ? (query.data ?? null) : null,
    loading: enabled && query.isFetching,
    error: enabled ? query.error : null,
  }
}
