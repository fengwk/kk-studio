import { scopedStorageKey } from '@/shared/deployment-scope'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { Activity, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore, type ComponentType, type ReactNode } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Folder, MessageCircle, PanelLeftOpen } from 'lucide-react'
import { useNavigate } from 'react-router'
import { ApiError, isNotFoundError } from '@/shared/api/client'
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
import type { OpenTarget, PaneRenderers } from './pane-target'
import { PaneLayout } from './panes'
import { chatSpaceKeys, cachedActiveMergeThreadIds, isThreadMergeQueryKey } from './queries'
import { indexRows, type TreeDrop, type TreeRow } from './resource-tree'
import { adaptChatSpaceTree } from './chat-space-tree'
import { SpaceMenu } from './SpaceMenu'
import { SpaceMembersDialog } from './SpaceMembersDialog'
import { SchedulesPanel } from './SchedulesPanel'
import { useChatSpaceRealtime } from './useChatSpaceRealtime'
import { useApplicationEventConnectionState } from '@/platform/app-events'
import { useChatSpacePanes } from './useChatSpacePanes'
import { DEFAULT_SIDEBAR_WIDTH, ChatSpaceSidebar, type SidebarTab } from './ChatSpaceSidebar'
import { ChatSpaceTree } from './ChatSpaceTree'
import { createChatSpaceSession, createGroup, deleteTreeRow, getChatSpaceTree, moveTreeRow, renameTreeRow, type TreeDeletion } from './chat-space-api'
import { applyChatSpaceTreeRename, chatSpaceTreeQuery } from './chat-space-tree-query'
import './chat-space-shell.css'

const chatSpaceErrors = {
  duplicate: 'chatSpace.nameExists',
  GROUP_NOT_EMPTY: 'chatSpace.folderNotEmpty',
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
  environments: ComponentType<{ writable: boolean; spaceId: string; userId: string; open: OpenTarget }>
  closeView: (viewId: string) => Promise<boolean>
  wrapPanes: (content: ReactNode, remove: (viewId: string) => void) => ReactNode
  link: { search: string; consume: () => void }
  initialIdePane?: Parameters<typeof useChatSpacePanes>[0]['initialIdePane']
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
  closeView, wrapPanes, link, initialIdePane, openCreateSpace, refreshSpaces, onAccessLost }: ChatSpaceShellProps & { tree: ChatSpaceTreeDTO; realtime: ReturnType<typeof useChatSpaceRealtime> }) {
  const { t } = useI18n()
  const query = useQueryClient()
  const navigate = useNavigate()
  const roots = useMemo(() => adaptChatSpaceTree(tree, t('chatSpace.session')), [t, tree])
  const index = useMemo(() => indexRows(roots), [roots])
  const key = scopedStorageKey(`chat-space-sidebar:${JSON.stringify([userId, space.id])}`)
  const [stored] = useState(() => loadSidebar(key))
  const [expanded, expand] = useState(() => new Set(stored.expanded ?? roots.map(row => row.id)))
  const [collapsed, setCollapsed] = useState(false)
  const [tab, setTab] = useState<SidebarTab>('directory')
  const [drawer, setDrawer] = useState(false)
  const [members, setMembers] = useState(false)
  const [selectedId, setSelectedId] = useState('')
  const [reveal, setReveal] = useState<{ id: string; token: number } | null>(null)
  const [focusTreeToken, setFocusTreeToken] = useState<number | null>(null)
  const [notice, report] = useState<string>()
  const [treeCreation, setTreeCreation] = useState<{ folderId: string | null }>()
  const [createdFolderId, setCreatedFolderId] = useState<string>()
  const [sessionCreation, setSessionCreation] = useState<{ groupId?: string }>()
  const [renaming, setRenaming] = useState<TreeRow>()
  const [renameRead, setRenameRead] = useState<{ row: TreeRow; tree: ChatSpaceTreeDTO }>()
  const [deletion, setDeletion] = useState<{ row: TreeRow; busy?: boolean; error?: string }>()
  const checkedRenameTree = renameRead && renameRead.row === renaming && BigInt(renameRead.tree.treeVersion) > BigInt(tree.treeVersion)
    ? renameRead.tree : tree
  const renameRow = renaming && findRow(checkedRenameTree, renaming)
  const deleteRow = deletion && findRow(tree, deletion.row)
  const deleteChange = deletion && !deletion.busy ? (!deleteRow ? t('chatSpace.directoryItemMissing')
    : deleteRow.parentId !== deletion.row.parentId ? t('chatSpace.directoryItemMoved')
    : deleteRow.name !== deletion.row.name ? t('chatSpace.renameConflict', { name: deleteRow.name })
    : !sameDeleteContents(deletion.row, deleteRow) ? t('chatSpace.deleteContentsChanged') : undefined) : undefined
  const mergeLockedKey = useSyncExternalStore(
    useCallback((onStoreChange: () => void) => query.getQueryCache().subscribe(event => {
      if (isThreadMergeQueryKey(event.query.queryKey, space.id)) onStoreChange()
    }), [query, space.id]),
    useCallback(() => cachedActiveMergeThreadIds(query, space.id).join(','), [query, space.id]),
  )
  const mergeLockedThreadIds = useMemo(
    () => new Set(mergeLockedKey ? mergeLockedKey.split(',') : []),
    [mergeLockedKey],
  )
  const isSessionMergeLocked = useCallback((sessionId: string) =>
    tree.sessions.some(session => session.id === sessionId && session.threads.some(thread => mergeLockedThreadIds.has(thread.id))),
  [mergeLockedThreadIds, tree.sessions])
  const sessionDeletionLocked = deletion?.row.kind === 'session' && isSessionMergeLocked(deletion.row.id)
  useEffect(() => {
    if (sessionDeletionLocked) setDeletion(undefined)
  }, [sessionDeletionLocked])
  const writable = space.archivedAt == null
  if (!writable && (treeCreation || sessionCreation || renaming || deletion)) {
    setTreeCreation(undefined)
    setSessionCreation(undefined)
    setRenaming(undefined)
    setDeletion(undefined)
  }
  const activeRename = useRef<TreeRow | undefined>(undefined)
  useLayoutEffect(() => {
    activeRename.current = renaming
    return () => { activeRename.current = undefined }
  }, [renaming])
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
    initialIdePane,
    report,
    focusTree,
  })
  const fullscreen = panes.layoutProps.fullscreen
  const openPane = panes.open
  const focusedPaneId = panes.layoutProps.state.focusedPaneId
  const focusedBinding = panes.focusedBinding
  const focusedResourceId = focusedBinding?.kind === 'thread' ? focusedBinding.threadId : undefined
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
        return t(chatSpaceErrors[reason as keyof typeof chatSpaceErrors])
      }
    }
    return t('shared.requestFailed')
  }
  async function write<T>(run: () => Promise<T>) {
    try {
      return await run()
    } catch (error) {
      if (isVersionConflict(error)) realtime.restartTree()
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
  const threadId = params.get('thread')
  useEffect(() => {
    if (!threadId) { consumed.current = ''; return }
    if (consumed.current === link.search) return
    consumed.current = link.search
    if (isCanonicalPositiveSigned64(threadId) && index.get(threadId)?.kind === 'thread') openPane({ kind: 'thread', threadId })
    else report(t('chatSpace.unavailable'))
    link.consume()
  }, [index, link, openPane, report, t, threadId])

  function closeDrawer() { restoreDrawerFocus.current = true; setDrawer(false) }
  const open: OpenTarget = (target, anchor, placement) => {
    // The picker or opened pane owns focus; the trigger is only the picker's return target.
    if (drawer) setDrawer(false)
    panes.open(target, drawer ? narrowTrigger.current : anchor, placement)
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
    if (row.kind === 'thread') open({ kind: 'thread', threadId: row.id }, anchor)
  }
  const toggle = useCallback((id: string, force?: boolean) => expand(old => {
    const next = new Set(old)
    if (force ?? !old.has(id)) next.add(id)
    else next.delete(id)
    return next
  }), [])
  function move(row: TreeRow, drop: TreeDrop) {
    void write(() => moveTreeRow(space.id, row, drop, tree)).then(() => {
      if (drop.parentId) toggle(drop.parentId, true)
    }).catch((error: Error) => report(error.message))
  }
  function findRow(snapshot: ChatSpaceTreeDTO, row: TreeRow) {
    const rows = snapshot === tree ? index : indexRows(adaptChatSpaceTree(snapshot, t('chatSpace.session')))
    const current = rows.get(row.id)
    return current?.kind === row.kind ? current : undefined
  }
  async function confirmRename(row: TreeRow, expectedName: string, name: string) {
    const treeKey = chatSpaceKeys.tree(space.id)
    const latest = (read: ChatSpaceTreeDTO) => {
      const cached = query.getQueryData<ChatSpaceTreeDTO>(treeKey)
      return cached && BigInt(cached.treeVersion) >= BigInt(read.treeVersion) ? cached : read
    }
    let snapshot = latest(checkedRenameTree)
    for (const retry of [false, true]) {
      if (activeRename.current !== row) return
      const currentRow = findRow(snapshot, row)
      if (currentRow?.name !== expectedName) {
        setRenameRead({ row, tree: snapshot })
        if (!currentRow) realtime.restartTree()
        return
      }
      if (currentRow.name === name) {
        setRenaming(undefined)
        return
      }
      try {
        const result = await renameTreeRow(space.id, row, name, snapshot.treeVersion)
        query.setQueryData<ChatSpaceTreeDTO>(treeKey, current => {
          const base = current && BigInt(current.treeVersion) >= BigInt(snapshot.treeVersion) ? current : snapshot
          return applyChatSpaceTreeRename(base, row, name, result.treeVersion)
        })
        setRenaming(undefined)
        return
      } catch (error) {
        if (!isVersionConflict(error)) throw new Error(errorText(error), { cause: error })
        if (retry) {
          realtime.restartTree()
          throw new Error(errorText(error), { cause: error })
        }
      }
      // An unrelated directory change can also bump the tree version.
      try {
        snapshot = latest(await getChatSpaceTree(space.id))
      } catch (error) {
        realtime.restartTree()
        throw new Error(errorText(error), { cause: error })
      }
    }
  }
  function sameDeleteContents(before: TreeRow, current: TreeRow): boolean {
    if (before === current) return true
    if (before.children.length !== current.children.length) return false
    if (!before.children.length) return true
    const latest = new Map(current.children.map(child => [child.id, child]))
    return before.children.every(child => {
      const next = latest.get(child.id)
      return next?.kind === child.kind && sameDeleteContents(child, next)
    })
  }
  function remove(row: TreeRow) {
    if (row.kind === 'session' && isSessionMergeLocked(row.id)) return
    if (row.kind !== 'thread') setDeletion({ row })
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
        directory: <ChatSpaceTree writable={writable} roots={roots} index={index} expanded={expanded} toggle={toggle} open={openRow}
          createFolder={folderId => setTreeCreation({ folderId })}
          createSession={groupId => setSessionCreation({ ...(groupId ? { groupId } : {}) })}
          selectedId={selectedId} onSelect={handleTreeSelect}
          reveal={reveal} onRevealHandled={handleRevealHandled}
          focusRequest={focusTreeToken} onFocusRequestHandled={handleFocusTreeHandled}
          rename={row => setRenaming(row)} remove={remove} removeDisabled={row => row.kind === 'session' && isSessionMergeLocked(row.id)} move={move} reportDrag={report} />,
        status: <Status spaces={spaces} onOpenThread={openStatusThread} />,
        environments: <Environments writable={writable} spaceId={space.id} userId={userId} open={open} />,
        schedules: <SchedulesPanel writable={writable} spaceId={space.id} userId={userId} tree={tree} collapsed={collapsed} drawerOpen={drawer}
          onOpenThread={threadId => openStatusThread(space.id, threadId)} />,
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
    {notice && <Dialog title={notice} onClose={() => report(undefined)}>{null}</Dialog>}
    {sessionCreation && <SessionCreationDialog spaceId={space.id} userId={userId} groupId={sessionCreation.groupId}
      onCancel={() => setSessionCreation(undefined)} onCreate={async (body: ChatSpaceSessionCreateDTO, key) => {
        const created = await createChatSpaceSession(space.id, body, key)
        setSessionCreation(undefined)
        open({ kind: 'thread', threadId: created.threadId })
      }} />}
    {treeCreation && <TreeCreationDialog folderId={treeCreation.folderId} treeVersion={tree.treeVersion}
      onCancel={() => setTreeCreation(undefined)} onCreate={async ({ folderId, name, expectedTreeVersion }) => {
        const group = await write(() => createGroup(space.id, { parentId: folderId, name, expectedTreeVersion }))
        setTreeCreation(undefined)
        setCreatedFolderId(group.id)
      }} />}
    {renaming && <NameDialog
      title={t('chatSpace.renameItem', { name: renaming.name })}
      headerIcon={renaming.kind === 'folder' ? <Folder aria-hidden="true" /> : <MessageCircle aria-hidden="true" />}
      initialName={renaming.name}
      confirmLabel={t('chatSpace.save')}
      onCancel={() => setRenaming(undefined)}
      unavailableMessage={renameRow ? undefined : t('chatSpace.renameUnavailable')}
      nameUpdate={renameRow && renameRow.name !== renaming.name ? {
        value: renameRow.name, message: t('chatSpace.renameConflict', { name: renameRow.name }),
        matchedMessage: t('chatSpace.renameAlreadyApplied', { name: renameRow.name }),
        useLabel: t('chatSpace.renameUseCurrent'), keepLabel: t('chatSpace.renameKeepDraft'),
      } : undefined}
      onConfirm={name => renameRow && confirmRename(renaming, renameRow.name, name)} />}
    <ConfirmActionModal pending={Boolean(deletion?.busy)} confirmDisabled={!deleteRow} error={deleteChange ?? deletion?.error}
      onClose={() => setDeletion(undefined)} modal={deletion ? {
        title: t('chatSpace.deleteItem', { name: deleteRow?.name ?? deletion.row.name }), description: t('chatSpace.deletePrompt'), tone: 'danger',
        confirmLabel: deleteChange && deleteRow ? t('chatSpace.deleteReview') : undefined,
        onConfirm: () => {
          if (!deleteRow || deleteRow.kind === 'thread') return
          if (deleteChange) { setDeletion({ row: deleteRow }); return }
          const { id, kind } = deleteRow
          const request: TreeDeletion = { id, kind, expectedTreeVersion: tree.treeVersion }
          setDeletion({ row: deleteRow, busy: true })
          void write(() => deleteTreeRow(space.id, request)).then(() => setDeletion(undefined))
            .catch((error: Error) => setDeletion(current => current?.row === deleteRow ? { row: deleteRow, error: error.message } : current))
        },
      } : null} />
  </div>
}
