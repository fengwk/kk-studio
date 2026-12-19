import { Activity, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type ComponentType, type ReactNode } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Folder, MessageCircle, Palette, PanelLeftOpen } from 'lucide-react'
import { useNavigate } from 'react-router'
import { ApiError, apiErrorDetail, isNotFoundError } from '@/shared/api/client'
import type { ChatSpaceDTO, ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Button } from '@/shared/ui/controls/Button'
import { PageLoading } from '@/shared/ui/feedback/PageLoading'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { NameDialog } from '@/shared/ui/overlays/NameDialog'
import { SessionCreationDialog } from './SessionCreationDialog'
import { TreeCreationDialog } from './TreeCreationDialog'
import type { ChatSpaceSessionCreateDTO } from '@/shared/api/generated/contracts'
import { isVersionConflict } from './chat-space-action-retry'
import type { IdePaneLocation, PaneRenderers, PaneOpenTarget } from './pane-target'
import { PaneLayout } from './panes'
import { chatSpaceKeys } from './queries'
import { indexRows, type TreeDrop, type TreeRow } from './resource-tree'
import { adaptChatSpaceTree } from './chat-space-tree'
import { SpaceMenu } from './SpaceMenu'
import { SpaceMembersDialog } from './SpaceMembersDialog'
import { SchedulesPanel } from './SchedulesPanel'
import { useChatSpaceRealtime } from './useChatSpaceRealtime'
import { useApplicationEventConnectionState, useApplicationEvents } from '@/platform/app-events'
import { useChatSpacePanes, type OpenTarget } from './useChatSpacePanes'
import { DEFAULT_SIDEBAR_WIDTH, ChatSpaceSidebar, type SidebarTab } from './ChatSpaceSidebar'
import { ChatSpaceTree } from './ChatSpaceTree'
import { createCanvas, createChatSpaceSession, createGroup, deleteTreeRow, getChatSpaceTree, moveTreeRow, readCanvasRevision, renameTreeRow, type TreeDeletion } from './chat-space-api'
import { applyChatSpaceTreeRename, chatSpaceTreeQuery } from './chat-space-tree-query'
import './chat-space-shell.css'

const chatSpaceErrors = {
  duplicate: 'chatSpace.nameExists',
  GROUP_NOT_EMPTY: 'chatSpace.folderNotEmpty',
  RESOURCE_IN_USE: 'chatSpace.inUse',
} as const

export type ChatSpaceShellProps = {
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
  status: ComponentType<{ spaces: ChatSpaceDTO[]; onOpenThread: (spaceId: string, threadId: string) => void }>
  environments: ComponentType<{ spaceId: string; userId: string; open: OpenTarget; paneLocation: IdePaneLocation }>
  closeView: (viewId: string) => Promise<boolean>
  wrapPanes: (content: ReactNode, remove: (viewId: string) => void) => ReactNode
  link: { search: string; consume: () => void }
}

export function ChatSpaceShell(props: ChatSpaceShellProps) {
  const { t } = useI18n()
  const [denied, setDenied] = useState(false)
  const { onAccessLost } = props
  const reject = useCallback(() => { setDenied(true); onAccessLost?.() }, [onAccessLost])
  const realtime = useChatSpaceRealtime(props.space.id, reject)
  const connection = useApplicationEventConnectionState()
  const { id } = props.space
  const tree = useQuery(chatSpaceTreeQuery(id))
  const notFound = isNotFoundError(tree.error)
  useEffect(() => { if (notFound) reject() }, [notFound, reject])
  if (denied || notFound || !tree.data) {
    const unavailable = denied || tree.isError
    const connectionMessage = !unavailable && connection.status === 'backoff'
      ? 'chatSpace.realtime.reconnecting'
      : !unavailable && connection.status === 'stopped'
        ? 'chatSpace.realtime.interrupted'
        : undefined
    const recoveryFailed = realtime.snapshotRecoveryFailed && !unavailable
    const title = unavailable
      ? 'chatSpace.unavailable'
      : recoveryFailed
        ? 'chatSpace.realtime.snapshotRecoveryFailed'
        : connectionMessage ?? 'chatSpace.loading'
    const retry = recoveryFailed
      ? <Button variant="secondary" loading={realtime.snapshotRecoveryLoading}
        onClick={realtime.retrySnapshotRecovery}>{t('chatSpace.realtime.retrySnapshot')}</Button>
      : undefined
    if (title === 'chatSpace.loading' || title === 'chatSpace.realtime.reconnecting') return <PageLoading label={t(title)} />
    return <StateBlock title={t(title)} tone={unavailable || recoveryFailed ? 'danger' : undefined} action={retry} />
  }
  return <Activity mode={props.verifyingAccess ? 'hidden' : 'visible'}>
    <ChatSpaceBody key={props.space.id} {...props} tree={tree.data} realtime={realtime} />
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

function ChatSpaceBody({ userId, space, spaces, tree, realtime, selectSpace, goToSettings, renderers, account, status: Status, environments: Environments,
  closeView, wrapPanes, link, openCreateSpace, refreshSpaces, onAccessLost }: ChatSpaceShellProps & { tree: ChatSpaceTreeDTO; realtime: ReturnType<typeof useChatSpaceRealtime> }) {
  const { t } = useI18n()
  const query = useQueryClient()
  const navigate = useNavigate()
  const events = useApplicationEvents()
  const roots = useMemo(() => adaptChatSpaceTree(tree, t('chatSpace.session')), [t, tree])
  const index = useMemo(() => indexRows(roots), [roots])
  const key = `chat-space-sidebar:${JSON.stringify([userId, space.id])}`
  const [stored] = useState(() => loadSidebar(key))
  const [expanded, expand] = useState(() => new Set(stored.expanded ?? roots.map(row => row.id)))
  const [collapsed, setCollapsed] = useState(false)
  const [tab, setTab] = useState<SidebarTab>('directory')
  const [drawer, setDrawer] = useState(false)
  const [members, setMembers] = useState(false)
  const [selectedId, setSelectedId] = useState('')
  const [reveal, setReveal] = useState<{ id: string; token: number } | null>(null)
  const [focusTreeToken, setFocusTreeToken] = useState<number | null>(null)
  const [notice, setNotice] = useState<{ title: string; detail?: string | null }>()
  const report = useCallback((title: string) => setNotice({ title }), [])
  const [treeCreation, setTreeCreation] = useState<{ kind: 'folder' | 'canvas'; folderId: string | null }>()
  const [createdFolderId, setCreatedFolderId] = useState<string>()
  const [sessionCreation, setSessionCreation] = useState<{ groupId?: string }>()
  const [renaming, setRenaming] = useState<TreeRow>()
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

  const panes = useChatSpacePanes({
    userId,
    space,
    rows: index,
    renderers,
    closeView,
    report,
    focusTree,
  })
  const fullscreen = panes.layoutProps.fullscreen
  const openPane = panes.open
  const focusedPaneId = panes.layoutProps.state.focusedPaneId
  const focusedBinding = panes.focusedBinding
  const focusedResourceId = focusedBinding?.kind === 'canvas' ? focusedBinding.canvasId
    : focusedBinding?.kind === 'thread' ? focusedBinding.threadId : undefined
  const { exitFullscreen } = panes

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
    revealSeqRef.current += 1
    setReveal({ id: resourceId, token: revealSeqRef.current })
    return true
  }, [index])

  // A created folder appears with the next directory snapshot; select and reveal it once it is listed.
  useEffect(() => {
    if (createdFolderId && syncSelectionToResource(createdFolderId)) setCreatedFolderId(undefined)
  }, [createdFolderId, syncSelectionToResource])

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

  const handleTreeSelect = useCallback((id: string) => setSelectedId(id), [])

  const handleRevealHandled = useCallback((token: number) => {
    setReveal(current => (current?.token === token ? null : current))
  }, [])

  const handleFocusTreeHandled = useCallback((token: number) => {
    setFocusTreeToken(current => (current === token ? null : current))
  }, [])
  const errorText = (error: unknown) => {
    if (isVersionConflict(error)) return t('chatSpace.versionConflict')
    if (error instanceof ApiError) {
      const reason = error.reason ?? error.code
      if (reason && Object.hasOwn(chatSpaceErrors, reason)) {
        const title = t(chatSpaceErrors[reason as keyof typeof chatSpaceErrors])
        const detail = reason === 'RESOURCE_IN_USE' ? apiErrorDetail(error) : null
        return detail ? `${title} ${detail}` : title
      }
    }
    return t('shared.requestFailed')
  }
  async function write<T>(run: () => Promise<T>) {
    try {
      return await run()
    } catch (error) {
      if (isVersionConflict(error)) events.restartResource({ kind: 'chat-space-tree', id: space.id })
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
    if (threadId && !canvasId && index.get(threadId)?.kind === 'thread') openPane({ kind: 'thread', threadId })
    else if (canvasId && !threadId && index.get(canvasId)?.kind === 'canvas') openPane({ kind: 'canvas', canvasId })
    else report(t('chatSpace.unavailable'))
    link.consume()
  }, [canvasId, index, link, openPane, report, t, threadId])

  function closeDrawer() { restoreDrawerFocus.current = true; setDrawer(false) }
  function open(target: PaneOpenTarget, anchor?: HTMLElement | null) {
    // The picker or opened pane owns focus; the trigger is only the picker's return target.
    if (drawer) setDrawer(false)
    panes.open(target, drawer ? narrowTrigger.current : anchor)
    if (target.kind === 'canvas' && focusedResourceId === target.canvasId) {
      syncSelectionToResource(target.canvasId)
    }
  }
  function openStatusThread(spaceId: string, threadId: string) {
    if (spaceId !== space.id) {
      const search = new URLSearchParams({ thread: threadId })
      void navigate({ pathname: `/spaces/${encodeURIComponent(spaceId)}`, search: search.toString() })
    } else if (index.get(threadId)?.kind === 'thread') {
      open({ kind: 'thread', threadId })
    } else {
      report(t('chatSpace.unavailable'))
    }
  }
  function openRow(row: TreeRow, anchor: HTMLElement) {
    if (row.kind === 'canvas') open({ kind: 'canvas', canvasId: row.id }, anchor)
    if (row.kind === 'thread') open({ kind: 'thread', threadId: row.id }, anchor)
  }
  const toggle = useCallback((id: string, force?: boolean) => expand(old => {
    const next = new Set(old)
    if (force ?? !old.has(id)) next.add(id)
    else next.delete(id)
    return next
  }), [])
  function move(row: TreeRow, drop: TreeDrop) {
    void write(() => moveTreeRow(space.id, row, drop, tree, index)).then(() => {
      if (drop.parentId) toggle(drop.parentId, true)
    }).catch((error: Error) => report(error.message))
  }
  async function confirmRename(row: TreeRow, name: string) {
    if (name === row.name) {
      setRenaming(undefined)
      return
    }
    try {
      const result = await renameTreeRow(space.id, row, name, tree.treeVersion)
      query.setQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(space.id), current =>
        current ? applyChatSpaceTreeRename(current, row, name, result.treeVersion) : current)
      setRenaming(undefined)
      return
    } catch (error) {
      if (!isVersionConflict(error)) {
        throw new Error(errorText(error), { cause: error })
      }
    }
    // Background tree changes (e.g. another session/thread update) bump treeVersion; retry once against the latest snapshot.
    let latest: ChatSpaceTreeDTO
    try {
      latest = await getChatSpaceTree(space.id)
    } catch (error) {
      events.restartResource({ kind: 'chat-space-tree', id: space.id })
      throw new Error(errorText(error), { cause: error })
    }
    const stillExists = row.kind === 'folder'
      ? latest.groups.some(group => group.id === row.id)
      : row.kind === 'canvas'
        ? latest.items.some(item => item.canvasId === row.id)
        : row.kind === 'session'
          ? latest.items.some(item => item.harnessSessionId === row.id)
          : false
    if (!stillExists) {
      events.restartResource({ kind: 'chat-space-tree', id: space.id })
      throw new Error(t('chatSpace.unavailable'))
    }
    try {
      const retried = await renameTreeRow(space.id, row, name, latest.treeVersion)
      query.setQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(space.id), current => {
        const base = current && BigInt(current.treeVersion) >= BigInt(latest.treeVersion) ? current : latest
        return applyChatSpaceTreeRename(base, row, name, retried.treeVersion)
      })
      setRenaming(undefined)
    } catch (retryError) {
      if (isVersionConflict(retryError)) events.restartResource({ kind: 'chat-space-tree', id: space.id })
      throw new Error(errorText(retryError), { cause: retryError })
    }
  }
  function remove(row: TreeRow) {
    const expectedTreeVersion = tree.treeVersion
    const { id, kind } = row
    if (kind === 'canvas') {
      void query.fetchQuery({
        queryKey: [...chatSpaceKeys.tree(space.id), 'canvasRevision', id],
        queryFn: ({ signal }) => readCanvasRevision(id, signal),
      }).then(expectedRevision => setDeletion({ row, request: { kind, id, expectedTreeVersion, expectedRevision } }))
        .catch(error => report(errorText(error)))
    } else if (kind === 'folder' || kind === 'session') setDeletion({ row, request: { kind, id, expectedTreeVersion } })
  }
  return <div className="chat-space-shell" data-fullscreen={fullscreen || undefined} data-drawer={drawer || undefined}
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
    <ChatSpaceSidebar fullscreen={fullscreen} collapsed={collapsed} onCollapsedChange={setCollapsed}
      tab={tab} onTabChange={setTab}
      storage={{ key, initialWidth: stored.width, expanded }}
      drawer={{ open: drawer, close: closeDrawer, closeRef: drawerClose }}
      spaceMenu={<SpaceMenu current={space} spaces={spaces} select={selectSpace} create={openCreateSpace}
        members={refreshSpaces && (() => setMembers(true))} />}
      panels={{
        directory: <ChatSpaceTree roots={roots} index={index} expanded={expanded} toggle={toggle} open={openRow}
          createCanvas={folderId => setTreeCreation({ kind: 'canvas', folderId })}
          createFolder={folderId => setTreeCreation({ kind: 'folder', folderId })}
          createSession={groupId => setSessionCreation({ ...(groupId ? { groupId } : {}) })}
          selectedId={selectedId} onSelect={handleTreeSelect}
          reveal={reveal} onRevealHandled={handleRevealHandled}
          focusRequest={focusTreeToken} onFocusRequestHandled={handleFocusTreeHandled}
          rename={row => setRenaming(row)} remove={remove} move={move} />,
        status: <Status spaces={spaces} onOpenThread={openStatusThread} />,
        environments: <Environments paneLocation={panes.idePaneLocation} spaceId={space.id} userId={userId} open={open} />,
        schedules: <SchedulesPanel spaceId={space.id} userId={userId} tree={tree} collapsed={collapsed} drawerOpen={drawer} />,
      }}
      account={() => account(panes.hasUnsentContent)} goToSettings={goToSettings} />
    <main className="chat-space-main" data-recovery-failed={realtime.snapshotRecoveryFailed || undefined} inert={drawer || undefined}>
      {realtime.snapshotRecoveryFailed && <div className="chat-space-realtime-warning" role="alert">
        <span>{t('chatSpace.realtime.snapshotRecoveryFailed')}</span>
        <Button variant="secondary" size="compact" loading={realtime.snapshotRecoveryLoading}
          onClick={realtime.retrySnapshotRecovery}>{t('chatSpace.realtime.retrySnapshot')}</Button>
      </div>}
      {wrapPanes(<PaneLayout {...panes.layoutProps} activeHeaderLeading={!fullscreen && <div className="chat-space-mobile-bar">
        <IconButton ref={narrowTrigger} className="chat-space-touch" label={t('chatSpace.expandSidebar')} onClick={() => setDrawer(true)}><PanelLeftOpen /></IconButton>
      </div>} />, panes.removeView)}
    </main>
    {members && refreshSpaces && <SpaceMembersDialog space={space} userId={userId} refreshSpaces={refreshSpaces}
      onLeft={() => onAccessLost?.()} close={() => setMembers(false)} />}
    {panes.confirmation}
    {notice && <Dialog title={notice.title} onClose={() => setNotice(undefined)}>
      {notice.detail && <p className="modal-body">{notice.detail}</p>}
    </Dialog>}
    {sessionCreation && <SessionCreationDialog spaceId={space.id} userId={userId} groupId={sessionCreation.groupId}
      onCancel={() => setSessionCreation(undefined)} onCreate={async (body: ChatSpaceSessionCreateDTO, key) => {
        const created = await createChatSpaceSession(space.id, body, key)
        setSessionCreation(undefined)
        open({ kind: 'thread', threadId: created.threadId })
      }} />}
    {treeCreation && <TreeCreationDialog kind={treeCreation.kind} folderId={treeCreation.folderId} treeVersion={tree.treeVersion}
      onCancel={() => setTreeCreation(undefined)} onCreate={async ({ folderId, name, expectedTreeVersion, key }) => {
        if (treeCreation.kind === 'folder') {
          const group = await write(() => createGroup(space.id, { parentId: folderId, name, expectedTreeVersion }))
          setTreeCreation(undefined)
          setCreatedFolderId(group.id)
          return
        }
        const canvas = await write(() => createCanvas(space.id, { groupId: folderId, title: name, expectedTreeVersion }, key))
        if (folderId) toggle(folderId, true)
        setTreeCreation(undefined)
        open({ kind: 'canvas', canvasId: canvas.canvasId })
      }} />}
    {renaming && <NameDialog
      title={t('chatSpace.renameItem', { name: renaming.name })}
      headerIcon={renaming.kind === 'folder' ? <Folder aria-hidden="true" /> : renaming.kind === 'canvas' ? <Palette aria-hidden="true" /> : <MessageCircle aria-hidden="true" />}
      initialName={renaming.name}
      confirmLabel={t('chatSpace.save')}
      onCancel={() => setRenaming(undefined)}
      onConfirm={name => confirmRename(renaming, name)} />}
    <ConfirmActionModal pending={Boolean(deletion?.busy)} error={deletion?.error} onClose={() => setDeletion(undefined)} modal={deletion ? {
      title: t('chatSpace.deleteItem', { name: deletion.row.name }), description: t('chatSpace.deletePrompt'), tone: 'danger',
      onConfirm: () => {
        setDeletion({ ...deletion, busy: true })
        void write(() => deleteTreeRow(space.id, deletion.request, deletion.row.itemId)).then(() => setDeletion(undefined))
          .catch((error: Error) => {
            const cause = error.cause
            if (cause instanceof ApiError && (cause.reason ?? cause.code) === 'RESOURCE_IN_USE') {
              setDeletion(undefined)
              setNotice({ title: t('chatSpace.inUse'), detail: apiErrorDetail(cause) })
            } else if (isVersionConflict(cause)) {
              setDeletion(undefined)
              report(error.message)
            } else setDeletion({ ...deletion, error: error.message })
          })
      },
    } : null} />
  </div>
}
