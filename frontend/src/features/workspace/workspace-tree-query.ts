import { queryOptions, type QueryClient } from '@tanstack/react-query'
import type { WorkspaceFolderDTO, WorkspaceThreadDTO, WorkspaceTreeDTO } from '@/shared/api/generated/contracts'
import type { WorkspaceThreadPatch } from '@/shared/app-events/protocol'
import { workspaceKeys } from './queries'
import { getWorkspaceTree } from './workspace-api'

export function workspaceTreeQuery(query: QueryClient, workspaceId: string) {
  const queryKey = workspaceKeys.tree(workspaceId)
  return queryOptions({ queryKey, queryFn: async ({ signal }) => {
    const before = query.getQueryData<WorkspaceTreeDTO>(queryKey)
    const snapshot = await getWorkspaceTree(workspaceId, signal)
    const current = query.getQueryData<WorkspaceTreeDTO>(queryKey)
    if (!current || current === before) return snapshot
    const version = BigInt(snapshot.treeVersion) - BigInt(current.treeVersion)
    if (version < 0n) return current
    if (version > 0n) return snapshot

    // Only reconcile rows that changed while this GET was in flight. A descendant can
    // change state without advancing the public root version, even at the same timestamp.
    const changed: WorkspaceThreadDTO[] = []
    collectChangedThreads(before?.treeVersion === current.treeVersion ? before.folders : [], current.folders, changed)
    return changed.reduce((tree, thread) => {
      return updateThread(tree, thread.id, row => BigInt(thread.version) >= BigInt(row.version) ? thread : row) ?? tree
    }, snapshot)
  } })
}

function collectChangedThreads(before: WorkspaceFolderDTO[], current: WorkspaceFolderDTO[], changed: WorkspaceThreadDTO[]) {
  if (before === current) return
  current.forEach((folder, i) => {
    const old = before[i]
    if (folder === old) return
    folder.resources.forEach((resource, j) => {
      const oldResource = old?.resources[j]
      if (resource === oldResource) return
      resource.threads?.forEach((row, k) => {
        if (row !== oldResource?.threads?.[k]) changed.push(row)
      })
    })
    collectChangedThreads(old?.children ?? [], folder.children, changed)
  })
}

/** Returns null for a missing target; only copies the path to a changed row. */
function updateThread(tree: WorkspaceTreeDTO, id: string, update: (row: WorkspaceThreadDTO) => WorkspaceThreadDTO): WorkspaceTreeDTO | null {
  function visit(folders: WorkspaceFolderDTO[]): WorkspaceFolderDTO[] | null {
    for (const [i, folder] of folders.entries()) {
      for (const [j, resource] of folder.resources.entries()) {
        const threads = resource.threads
        const k = threads?.findIndex(row => row.id === id) ?? -1
        if (!threads || k < 0) continue
        const row = update(threads[k])
        if (row === threads[k]) return folders
        const resources = folder.resources.slice()
        const next = threads.slice()
        next[k] = row
        resources[j] = { ...resource, threads: next }
        const result = folders.slice()
        result[i] = { ...folder, resources }
        return result
      }
      const children = visit(folder.children)
      if (!children) continue
      if (children === folder.children) return folders
      const result = folders.slice()
      result[i] = { ...folder, children }
      return result
    }
    return null
  }
  const folders = visit(tree.folders)
  return folders === null ? null : folders === tree.folders ? tree : { ...tree, folders }
}

/** Returns null when a full recovery is needed. */
export function applyWorkspaceThreadPatch(tree: WorkspaceTreeDTO, patch: WorkspaceThreadPatch): WorkspaceTreeDTO | null {
  const structure = BigInt(patch.treeVersion) - BigInt(tree.treeVersion)
  if (structure !== 0n) return structure > 0n ? null : tree
  const thread = patch.thread
  // The event carries a complete row, not a delta from the previous thread version.
  return updateThread(tree, thread.id, row => {
    const version = BigInt(thread.version) - BigInt(row.version)
    if (version < 0n) return row
    if (version === 0n && thread.title === row.title && thread.state === row.state
      && (thread.reason ?? null) === (row.reason ?? null) && thread.lastActivityAt === row.lastActivityAt) return row
    return thread
  })
}
