import { useEffect } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { useApplicationEvents } from '@/shared/app-events'
import { isWorkspaceThreadPatch, type WorkspaceThreadPatch } from '@/shared/app-events/protocol'
import type { WorkspaceTreeDTO } from '@/shared/api/generated/contracts'
import { isRecord } from '@/shared/lib/value'
import { workspaceKeys } from './queries'
import { applyWorkspaceThreadPatch } from './workspace-tree-query'

function isFirstScheduleRunsPage(queryKey: readonly unknown[], spaceId: string, scheduleId?: string): boolean {
  if (queryKey[0] !== 'workspaces' || queryKey[1] !== spaceId || queryKey[2] !== 'schedules' || queryKey[4] !== 'runs') {
    return false
  }
  if (scheduleId && queryKey[3] !== scheduleId) return false
  const cursor = queryKey[5]
  return isRecord(cursor) && cursor.before === null
}

export function useWorkspaceRealtime(spaceId: string, onAccessLost?: () => void) {
  const query = useQueryClient()
  const events = useApplicationEvents()
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | undefined
    const treeKey = workspaceKeys.tree(spaceId)
    const treeFilter = { queryKey: treeKey, exact: true }
    const readTree = () => query.getQueryData<WorkspaceTreeDTO>(treeKey)
    let requiredVersion: bigint | undefined
    const unapplied = new Map<string, WorkspaceThreadPatch>()
    let recoverTree = false, schedules = false
    let active = true

    async function refreshTree(force: boolean, version: bigint | undefined, patches: WorkspaceThreadPatch[]) {
      const needsRecovery = () => {
        if (force) return true
        const current = readTree()
        if (!current) return version !== undefined || patches.length > 0
        return (version !== undefined && BigInt(current.treeVersion) < version)
          || patches.some(patch => applyWorkspaceThreadPatch(current, patch) !== current)
      }
      if (!needsRecovery()) return
      // Join a local write refresh if it already covers this topology. If it predates a
      // recovery signal, or finished with an older structure, read once more afterwards.
      const wasFetching = query.getQueryState(treeKey)?.fetchStatus === 'fetching'
      await query.invalidateQueries(treeFilter, { cancelRefetch: false })
      if (active && wasFetching && needsRecovery()) {
        await query.invalidateQueries(treeFilter, { cancelRefetch: false })
      }
    }
    const scheduleIds = new Set<string>()
    let allScheduleRuns = false
    function flush() {
      clearTimeout(timer)
      timer = undefined
      void refreshTree(recoverTree, requiredVersion, [...unapplied.values()])
      recoverTree = false
      requiredVersion = undefined
      unapplied.clear()
      if (schedules) {
        void query.invalidateQueries({ queryKey: workspaceKeys.schedules(spaceId), exact: true })
        if (allScheduleRuns) {
          void query.invalidateQueries({ predicate: q => isFirstScheduleRunsPage(q.queryKey, spaceId) })
        } else {
          for (const id of scheduleIds) {
            void query.invalidateQueries({ queryKey: workspaceKeys.scheduleRuns(spaceId, id, null), exact: true })
          }
        }
      }
      schedules = allScheduleRuns = false
      scheduleIds.clear()
    }
    function sync() { if (active) { recoverTree = schedules = allScheduleRuns = true; flush() } }
    const unsubscribe = events.subscribe({ kind: 'workspace', id: spaceId }, {
      onSubscribed: sync, onResync: sync,
      onError: code => {
        if (!active) return
        if (code !== 'RESOURCE_NOT_FOUND') { sync(); return }
        active = false
        clearTimeout(timer)
        void query.cancelQueries()
        onAccessLost?.()
      },
      onEvent: (name, data) => {
        if (!active) return
        if (name === 'tree' && isRecord(data) && typeof data.treeVersion === 'string') {
          const current = readTree()
          const version = BigInt(data.treeVersion)
          if ((requiredVersion !== undefined && version <= requiredVersion)
            || (current && version <= BigInt(current.treeVersion))) return
          requiredVersion = version
        } else if (name === 'threads') {
          if (isWorkspaceThreadPatch(data)) {
            const current = readTree()
            const updated = current && applyWorkspaceThreadPatch(current, data)
            if (updated) {
              if (updated !== current) query.setQueryData(treeKey, updated)
              return
            }
            unapplied.set(data.thread.id, data)
          } else {
            recoverTree = true
          }
        } else if (name === 'schedules') {
          schedules = true
          const scheduleId = isRecord(data) && typeof data.scheduleId === 'string' ? data.scheduleId : null
          if (scheduleId) scheduleIds.add(scheduleId)
          else allScheduleRuns = true
        }
        else return
        timer ??= setTimeout(flush, 500)
      },
    })
    return () => { active = false; unsubscribe(); clearTimeout(timer) }
  }, [events, onAccessLost, query, spaceId])
}
