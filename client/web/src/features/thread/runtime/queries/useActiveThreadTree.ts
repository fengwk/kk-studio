import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { harnessService } from '@/shared/api/harness-service'
import { useApplicationEvents } from '@/platform/app-events'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { queryKeys } from '@/shared/lib/query-keys'
import type { HarnessThreadTreeNodeDTO } from '@/shared/api/generated/contracts'
import { projectThreadTree } from '@/features/thread/runtime/thread-panel/active-thread-tree'

/** Subscribe using the pane's thread ID; only an oversized WS frame needs an HTTP tree read. */
export function useActiveThreadTree(boundThreadId: string | null) {
  const queryClient = useQueryClient()
  const applicationEvents = useApplicationEvents()
  const [failedThreadId, setFailedThreadId] = useState<string | null>(null)
  const boundQueryKey = useMemo(() => queryKeys.threads.tree(boundThreadId ?? ''), [boundThreadId])
  const acceptTree = useCallback((nodes: HarnessThreadTreeNodeDTO[]) => {
    const tree = projectThreadTree(nodes)
    const previous = queryClient.getQueryData<HarnessThreadTreeNodeDTO[]>(boundQueryKey)
    const previousRoot = previous?.find(node => node.parentThreadId == null)?.threadId
    if (tree.root == null || boundThreadId == null || !tree.nodesById.has(boundThreadId)
      || (previousRoot != null && tree.root.threadId !== previousRoot)) {
      throw new Error('thread tree does not match the requested execution scope')
    }
    return nodes
  }, [boundQueryKey, boundThreadId, queryClient])
  const fetchTreeNodes = useCallback(async ({ signal }: { signal: AbortSignal }) =>
    acceptTree(await harnessService.getThreadTree(boundThreadId ?? '', { signal })), [acceptTree, boundThreadId])
  const treeQuery = useQuery({ queryKey: boundQueryKey, queryFn: fetchTreeNodes, enabled: false })
  const projection = useMemo(() => projectThreadTree(treeQuery.data ?? []), [treeQuery.data])
  const overflowRead = useRef<{ pending: boolean } | null>(null)
  const cancelTreeRead = useCallback(() => {
    if (overflowRead.current == null) return
    overflowRead.current = null
    void queryClient.cancelQueries({ queryKey: boundQueryKey, exact: true })
  }, [boundQueryKey, queryClient])
  useEffect(() => cancelTreeRead, [cancelTreeRead])
  const requestTreeRefresh = useCallback(() => {
    if (boundThreadId != null && !applicationEvents.requestResourceRefresh({ kind: 'thread-tree', id: boundThreadId })) {
      setFailedThreadId(boundThreadId)
    }
  }, [applicationEvents, boundThreadId])
  const readOversizedTree = useCallback(async () => {
    if (overflowRead.current != null) {
      overflowRead.current.pending = true
      return
    }
    const read = { pending: false }
    overflowRead.current = read
    try {
      do {
        read.pending = false
        await queryClient.fetchQuery({ queryKey: boundQueryKey, queryFn: fetchTreeNodes, staleTime: 0, retry: false })
        if (overflowRead.current !== read) return
        setFailedThreadId(current => current === boundThreadId ? null : current)
      } while (read.pending)
    } catch {
      if (overflowRead.current === read) setFailedThreadId(boundThreadId)
    } finally {
      if (overflowRead.current === read) overflowRead.current = null
    }
  }, [boundQueryKey, boundThreadId, fetchTreeNodes, queryClient])
  useResourceSync(boundThreadId == null ? null : { kind: 'thread-tree', id: boundThreadId }, {
    sync: requestTreeRefresh,
    syncOnSubscribed: false,
    onSubscribed: cancelTreeRead,
    onSnapshotRef: () => { void readOversizedTree() },
    onError: () => setFailedThreadId(boundThreadId),
    onEvent: (name, data) => {
      if (name !== 'snapshot') return
      try {
        const nodes = acceptTree((data as { nodes: HarnessThreadTreeNodeDTO[] }).nodes)
        cancelTreeRead()
        queryClient.setQueryData(boundQueryKey, nodes)
        setFailedThreadId(null)
      } catch {
        setFailedThreadId(boundThreadId)
      }
    },
  })
  const { rows, nodesById, root } = projection
  const activeCount = useMemo(
    () => rows.reduce((count, row) => (row.node.status !== 'IDLE' ? count + 1 : count), 0),
    [rows],
  )
  const isError = boundThreadId != null && (failedThreadId === boundThreadId || treeQuery.isError)
  return {
    rows,
    root,
    rootThreadId: root?.threadId ?? null,
    nodesById,
    activeCount,
    isLoading: boundThreadId != null && treeQuery.data == null && !isError,
    isError,
    refreshFailed: isError && treeQuery.data != null,
    refetch: requestTreeRefresh,
  }
}
