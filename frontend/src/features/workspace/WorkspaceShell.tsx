import { Activity, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type ComponentType, type ReactNode } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { PanelLeftOpen } from 'lucide-react'
import { ApiError, apiErrorDetail, isConflictReason, isNotFoundError } from '@/shared/api/client'
import type { ChatSpaceDTO, ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { CanvasCreationDialog } from './CanvasCreationDialog'
import { isVersionConflict } from './workspace-action-retry'
import type { PaneRenderers, PaneOpenTarget } from './pane-target'
import { PaneLayout } from './panes'
import { workspaceKeys } from './queries'
import { indexRows, type TreeDrop, type TreeRow } from './resource-tree'
import { adaptChatSpaceTree } from './chat-space-tree'
import { SpaceMenu } from './SpaceMenu'
import { SpaceMembersDialog } from './SpaceMembersDialog'
import { SpaceEnvironments } from './SpaceEnvironments'
import { useWorkspaceRealtime } from './useWorkspaceRealtime'
import { useWorkspacePanes, type OpenTarget } from './useWorkspacePanes'
import { DEFAULT_SIDEBAR_WIDTH, WorkspaceSidebar, type SidebarTab } from './WorkspaceSidebar'
import { WorkspaceTree } from './WorkspaceTree'
import { createCanvas, createGroup, deleteTreeRow, moveTreeRow, readCanvasRevision, renameTreeRow, type TreeDeletion } from './workspace-api'
import { workspaceTreeQuery } from './workspace-tree-query'
import './workspace-shell.css'

const workspaceErrors = {
  duplicate: 'workspace.nameExists',
  FOLDER_NAME_EXISTS: 'workspace.nameExists',
  THREAD_NAME_EXISTS: 'workspace.nameExists',
  THREAD_RENAME_RETRY: 'workspace.versionConflict',
  FOLDER_NOT_EMPTY: 'workspace.folderNotEmpty',
  GROUP_NOT_EMPTY: 'workspace.folderNotEmpty',
  LAST_ROOT_FOLDER: 'workspace.lastRoot', RESOURCE_IN_USE: 'workspace.inUse',
  EXECUTION_NOT_SETTLED: 'workspace.notSettled',
} as const

export type WorkspaceShellProps = {
  userId: string
  space: ChatSpaceDTO
  spaces: ChatSpaceDTO[]
  selectSpace: (id: string) => void
  goToSettings: () => void
  onAccessLost?: () => void
  openCreateSpace?: () => void
  refreshSpaces?: () => Promise<void>
  verifyingAccess?: boolean
  renderers: Partial<PaneRenderers>
  account: (unsent: boolean) => ReactNode
  environments?: ComponentType<{ open: OpenTarget }>
  closeView: (viewId: string) => Promise<boolean>
  wrapPanes: (content: ReactNode, remove: (viewId: string) => void) => ReactNode
  link: { search: string; consume: () => void }
}

export function WorkspaceShell(props: WorkspaceShellProps) {
  const { t } = useI18n()
  const [denied, setDenied] = useState(false)
  const { onAccessLost } = props
  const reject = useCallback(() => { setDenied(true); onAccessLost?.() }, [onAccessLost])
  useWorkspaceRealtime(props.space.id, reject)
  const query = useQueryClient()
  const { id, treeVersion } = props.space
  const tree = useQuery({ ...workspaceTreeQuery(query, id), enabled: !denied })
  useEffect(() => {
    const loaded = query.getQueryData<ChatSpaceTreeDTO>(workspaceKeys.tree(id))
    if (loaded && BigInt(loaded.treeVersion) < BigInt(treeVersion)) {
      void query.invalidateQueries({ queryKey: workspaceKeys.tree(id), exact: true })
    }
  }, [id, query, treeVersion])
  const notFound = isNotFoundError(tree.error)
  useEffect(() => { if (notFound) reject() }, [notFound, reject])
  if (denied || notFound || !tree.data) {
    const unavailable = denied || tree.isError
    return <StateBlock title={t(unavailable ? 'workspace.unavailable' : 'workspace.loading')} tone={unavailable ? 'danger' : undefined} />
  }
  return <Activity mode={props.verifyingAccess ? 'hidden' : 'visible'}>
    <WorkspaceBody key={props.space.id} {...props} tree={tree.data} />
  </Activity>
}

function loadSidebar(key: string): { width: number; expanded?: string[] } {
  try {
    const value = JSON.parse(localStorage.getItem(key) ?? 'null') as { width?: unknown; expanded?: unknown } | null
    if (value && typeof value.width === 'number' && Array.isArray(value.expanded) && value.expanded.every(id => typeof id === 'string')) {
      return { width: value.width, expanded: value.expanded }
    }
  } catch { /* Local storage may be unavailable. */ }
  return { width: DEFAULT_SIDEBAR_WIDTH }
}

function isNarrowViewport() {
  if (typeof window === 'undefined') return false
  return (typeof window.matchMedia === 'function' && window.matchMedia('(max-width: 640px)').matches)
    || window.innerWidth <= 640
}

function WorkspaceBody({ userId, space, spaces, tree, selectSpace, goToSettings, renderers, account, environments: Environments,
  closeView, wrapPanes, link, openCreateSpace, refreshSpaces, onAccessLost }: WorkspaceShellProps & { tree: ChatSpaceTreeDTO }) {
  const { t } = useI18n()
  const query = useQueryClient()
  const roots = useMemo(() => adaptChatSpaceTree(tree, t('workspace.session')), [t, tree])
  const index = useMemo(() => indexRows(roots), [roots])
  const key = `workspace-sidebar:${JSON.stringify([userId, space.id])}`
  const [stored] = useState(() => loadSidebar(key))
  const [expanded, expand] = useState(() => new Set(stored.expanded ?? roots.map(row => row.id)))
  const [collapsed, setCollapsed] = useState(false)
  const [tab, setTab] = useState<SidebarTab>('directory')
  const [drawer, setDrawer] = useState(false)
  const [members, setMembers] = useState(false)
  const [selectedId, setSelectedId] = useState('')
  const [lastDirectoryId, setLastDirectoryId] = useState<string | undefined>(undefined)
  const [reveal, setReveal] = useState<{ id: string; token: number } | null>(null)
  const [focusTreeToken, setFocusTreeToken] = useState<number | null>(null)
  const [notice, setNotice] = useState<{ title: string; detail?: string | null }>()
  const report = useCallback((title: string) => setNotice({ title }), [])
  const [creation, setCreation] = useState<string>()
  const [deletion, setDeletion] = useState<{ row: TreeRow; request: TreeDeletion; busy?: boolean; error?: string }>()
  const narrowTrigger = useRef<HTMLButtonElement>(null)
  const drawerClose = useRef<HTMLButtonElement>(null)
  const restoreDrawerFocus = useRef(false)
  const drawerOpenedForTreeRef = useRef(false)
  const drawerRef = useRef(drawer)
  const consumed = useRef('')
  const revealSeqRef = useRef(0)
  const focusTreeSeqRef = useRef(0)
  const exitFullscreenRef = useRef<() => void>(() => {})
  const lastSyncedPaneRef = useRef<{ paneId: string; resourceId?: string; resolved: boolean } | null>(null)

  const focusTree = useCallback(() => {
    exitFullscreenRef.current()
    setCollapsed(false)
    setTab('directory')
    if (isNarrowViewport() && !drawerRef.current) {
      drawerOpenedForTreeRef.current = true
      setDrawer(true)
    }
    focusTreeSeqRef.current += 1
    setFocusTreeToken(focusTreeSeqRef.current)
  }, [])

  const panes = useWorkspacePanes({
    userId,
    space: { ...space, defaultYoloEnabled: false },
    rows: index,
    roots,
    renderers,
    closeView,
    report,
    focusTree,
    draftDirectoryItemId: lastDirectoryId ?? (selectedId || undefined),
  })
  const fullscreen = panes.layoutProps.fullscreen
  const openPane = panes.open
  const focusedPaneId = panes.layoutProps.state.focusedPaneId
  const focusedBinding = panes.focusedBinding
  const focusedResourceId = focusedBinding?.kind === 'thread'
    ? focusedBinding.threadId
    : focusedBinding?.kind === 'canvas'
      ? focusedBinding.canvasId
      : undefined
  const { exitFullscreen, syncEmptyDraftsToDirectory } = panes

  useLayoutEffect(() => {
    exitFullscreenRef.current = exitFullscreen
    drawerRef.current = drawer
  }, [drawer, exitFullscreen])

  const syncSelectionToResource = useCallback((resourceId: string) => {
    const row = index.get(resourceId)
    if (!row) return false
    const ancestors: string[] = []
    for (let parentId = row.parentId; parentId; parentId = index.get(parentId)?.parentId ?? null) {
      ancestors.push(parentId)
    }
    if (ancestors.length > 0) {
      expand(old => {
        if (ancestors.every(id => old.has(id))) return old
        const next = new Set(old)
        ancestors.forEach(id => next.add(id))
        return next
      })
    }
    setSelectedId(resourceId)
    setLastDirectoryId(resourceId)
    revealSeqRef.current += 1
    setReveal({ id: resourceId, token: revealSeqRef.current })
    return true
  }, [index])

  useEffect(() => {
    const prev = lastSyncedPaneRef.current
    if (
      prev
      && prev.paneId === focusedPaneId
      && prev.resourceId === focusedResourceId
      && (prev.resolved || !focusedResourceId)
    ) {
      return
    }
    if (!focusedResourceId) {
      lastSyncedPaneRef.current = { paneId: focusedPaneId, resourceId: undefined, resolved: true }
      return
    }
    const resolved = syncSelectionToResource(focusedResourceId)
    lastSyncedPaneRef.current = { paneId: focusedPaneId, resourceId: focusedResourceId, resolved }
  }, [focusedPaneId, focusedResourceId, syncSelectionToResource])

  const handleTreeSelect = useCallback((id: string, userInitiated: boolean) => {
    setSelectedId(id)
    if (userInitiated) {
      setLastDirectoryId(id)
      syncEmptyDraftsToDirectory(id)
    }
  }, [syncEmptyDraftsToDirectory])

  const handleRevealHandled = useCallback((token: number) => {
    setReveal(current => (current?.token === token ? null : current))
  }, [])

  const handleFocusTreeHandled = useCallback((token: number) => {
    setFocusTreeToken(current => (current === token ? null : current))
  }, [])
  const errorText = (error: unknown) => {
    if (isVersionConflict(error)) return t('workspace.versionConflict')
    if (error instanceof ApiError) {
      const reason = error.reason ?? error.code
      if (reason && Object.hasOwn(workspaceErrors, reason)) {
        const title = t(workspaceErrors[reason as keyof typeof workspaceErrors])
        const detail = reason === 'RESOURCE_IN_USE' ? apiErrorDetail(error) : null
        return detail ? `${title} ${detail}` : title
      }
    }
    return t('shared.requestFailed')
  }
  const refresh = () => query.invalidateQueries({ queryKey: workspaceKeys.tree(space.id), exact: true })
  async function write<T>(run: () => Promise<T>) {
    try {
      const result = await run()
      await refresh()
      return result
    } catch (error) {
      if (isVersionConflict(error) || isConflictReason(error, 'THREAD_RENAME_RETRY')) await refresh()
      throw new Error(errorText(error), { cause: error })
    }
  }
  useLayoutEffect(() => {
    if (drawer) {
      if (drawerOpenedForTreeRef.current) {
        drawerOpenedForTreeRef.current = false
      } else {
        drawerClose.current?.focus()
      }
    } else {
      drawerOpenedForTreeRef.current = false
      if (restoreDrawerFocus.current) {
        restoreDrawerFocus.current = false
        narrowTrigger.current?.focus()
      }
    }
  }, [drawer])

  const params = new URLSearchParams(link.search)
  const canvasId = params.get('canvas')
  const threadId = params.get('thread')
  useEffect(() => {
    if (!canvasId && !threadId) { consumed.current = ''; return }
    if (consumed.current === link.search) return
    consumed.current = link.search
    if (canvasId && !threadId && index.get(canvasId)?.kind === 'canvas') openPane({ kind: 'canvas', canvasId })
    else report(t('workspace.unavailable'))
    link.consume()
  }, [canvasId, index, link, openPane, report, t, threadId])

  function closeDrawer() { restoreDrawerFocus.current = true; setDrawer(false) }
  function open(target: PaneOpenTarget, anchor?: HTMLElement | null) {
    // The picker or opened pane owns focus; the trigger is only the picker's return target.
    if (drawer) setDrawer(false)
    panes.open(target, drawer ? narrowTrigger.current : anchor)
    if (target.kind === 'thread' && focusedResourceId === target.threadId) {
      syncSelectionToResource(target.threadId)
    } else if (target.kind === 'canvas' && focusedResourceId === target.canvasId) {
      syncSelectionToResource(target.canvasId)
    }
  }
  function openRow(row: TreeRow, anchor: HTMLElement) {
    if (row.kind === 'thread') open({ kind: 'thread', threadId: row.id }, anchor)
    if (row.kind === 'canvas') open({ kind: 'canvas', canvasId: row.id }, anchor)
  }
  const toggle = useCallback((id: string, force?: boolean) => expand(old => {
    const next = new Set(old)
    if (force ?? !old.has(id)) next.add(id)
    else next.delete(id)
    return next
  }), [])
  function create(_kind: 'canvas', parentId?: string) {
    if (parentId) setCreation(parentId)
  }
  function move(row: TreeRow, drop: TreeDrop) {
    void write(() => moveTreeRow(space.id, row, drop, tree, index)).then(() => {
      if (drop.parentId) toggle(drop.parentId, true)
    }).catch((error: Error) => report(error.message))
  }
  function remove(row: TreeRow) {
    const expectedTreeVersion = tree.treeVersion
    const { id, kind } = row
    if (kind === 'canvas') {
      void query.fetchQuery({
        queryKey: [...workspaceKeys.tree(space.id), 'canvasRevision', id],
        queryFn: ({ signal }) => readCanvasRevision(id, signal),
      }).then(expectedRevision => setDeletion({ row, request: { kind, id, expectedTreeVersion, expectedRevision } }))
        .catch(error => report(errorText(error)))
    } else if (kind === 'folder') setDeletion({ row, request: { kind, id, expectedTreeVersion } })
    else report(t('workspace.unavailable'))
  }
  return <div className="workspace-shell" data-fullscreen={fullscreen || undefined} data-drawer={drawer || undefined}
    onKeyDown={event => {
      if (
        event.key === 'Escape' &&
        drawer &&
        !event.defaultPrevented &&
        event.target instanceof Node &&
        event.currentTarget.contains(event.target)
      ) {
        event.stopPropagation()
        closeDrawer()
      }
    }}>
    <WorkspaceSidebar fullscreen={fullscreen} collapsed={collapsed} onCollapsedChange={setCollapsed}
      tab={tab} onTabChange={setTab}
      storage={{ key, initialWidth: stored.width, expanded }}
      drawer={{ open: drawer, close: closeDrawer, closeRef: drawerClose }}
      spaceMenu={<SpaceMenu current={space} spaces={spaces} select={selectSpace} create={openCreateSpace}
        members={refreshSpaces && (() => setMembers(true))} />}
      inbox={null}
      needsAttention={[...index.values()].some(row => row.kind === 'thread' && row.thread.state === 'NEEDS_YOU')}
      panels={{
        directory: <WorkspaceTree roots={roots} index={index} expanded={expanded} toggle={toggle} open={openRow} create={create}
          treeVersion={tree.treeVersion} selectedId={selectedId} onSelect={handleTreeSelect}
          reveal={reveal} onRevealHandled={handleRevealHandled}
          focusRequest={focusTreeToken} onFocusRequestHandled={handleFocusTreeHandled}
          createDirectory={async ({ name, folderId, expectedTreeVersion }) => {
            const result = await write(() => createGroup(space.id, { parentId: folderId ?? null, name, expectedTreeVersion }))
            return result.id
          }}
          rename={async (row, name) => { await write<unknown>(() => renameTreeRow(space.id, row, name, tree.treeVersion)) }} remove={remove} move={move} />,
        environments: <SpaceEnvironments spaceId={space.id} userId={userId} />,
        status: null,
        schedules: null,
      }}
      enabledTabs={['directory', 'environments']}
      environments={Environments && tab === 'directory' && <Environments open={open} />}
      account={() => account(panes.hasUnsentContent)} goToSettings={goToSettings} />
    <main className="workspace-main" inert={drawer || undefined}>
      {wrapPanes(<PaneLayout {...panes.layoutProps} activeHeaderLeading={!fullscreen && <div className="workspace-mobile-bar">
        <IconButton ref={narrowTrigger} className="workspace-touch" label={t('workspace.expandSidebar')} onClick={() => setDrawer(true)}><PanelLeftOpen /></IconButton>
      </div>} />, panes.removeView)}
    </main>
    {members && refreshSpaces && <SpaceMembersDialog space={space} userId={userId} refreshSpaces={refreshSpaces}
      onLeft={() => onAccessLost?.()} close={() => setMembers(false)} />}
    {panes.confirmation}
    {notice && <Dialog title={notice.title} onClose={() => setNotice(undefined)}>
      {notice.detail && <p className="modal-body">{notice.detail}</p>}
    </Dialog>}
    {creation && <CanvasCreationDialog folderId={creation} treeVersion={tree.treeVersion}
      onCancel={() => setCreation(undefined)} onCreate={async ({ folderId, name, expectedTreeVersion, key }) => {
        const canvas = await write(() => createCanvas(space.id, { groupId: folderId, title: name, expectedTreeVersion }, key))
        toggle(folderId, true); setCreation(undefined); open({ kind: 'canvas', canvasId: canvas.canvasId })
      }} />}
    <ConfirmActionModal pending={Boolean(deletion?.busy)} error={deletion?.error} onClose={() => setDeletion(undefined)} modal={deletion ? {
      title: t('workspace.deleteItem', { name: deletion.row.name }), description: t('workspace.deletePrompt'), tone: 'danger',
      onConfirm: () => {
        setDeletion({ ...deletion, busy: true })
        void write(() => deleteTreeRow(space.id, deletion.request, deletion.row.itemId)).then(() => setDeletion(undefined))
          .catch((error: Error) => {
            const cause = error.cause
            if (cause instanceof ApiError && (cause.reason ?? cause.code) === 'RESOURCE_IN_USE') {
              setDeletion(undefined)
              setNotice({ title: t('workspace.inUse'), detail: apiErrorDetail(cause) })
            } else if (isVersionConflict(cause)) {
              setDeletion(undefined)
              report(error.message)
            } else setDeletion({ ...deletion, error: error.message })
          })
      },
    } : null} />
  </div>
}
