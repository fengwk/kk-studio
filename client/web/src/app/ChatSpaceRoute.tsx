import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { QueryClient, QueryClientProvider, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, Navigate, useLocation, useNavigate, useParams } from 'react-router'
import { AccountMenu } from '@/features/account/AccountMenu'
import { useAccount } from '@/features/account/account-context'
import { SpaceEnvironments } from '@/features/environment/SpaceEnvironments'
import { IdePaneCloseContext } from '@/features/environment/ide/ide-pane-close'
import { IdeBrowserSessionProvider } from '@/features/environment/ide/IdeBrowserSessionProvider'
import { IdeWorkspaceProvider } from '@/features/environment/ide/IdeWorkspaceProvider'
import { parseIdeTabIntent } from '@/features/environment/ide/ide-tab-link'
import type { VsCodeTarget } from '@/features/environment/ide/ide-workspace-context'
import { createUuid } from '@/shared/lib/uuid'
import { scopedStorageKey } from '@/shared/deployment-scope'
import { VsCodePaneRenderer } from '@/features/environment/ide/VsCodePaneRenderer'
import { ThreadPaneRenderer } from '@/features/thread/chat-space'
import { StatusPanel } from '@/features/thread/chat-space/StatusPanel'
import { ChatSpaceShell, type ChatSpaceShellProps } from '@/features/chat-space/ChatSpaceShell'
import type { PaneRenderers } from '@/features/chat-space/pane-target'
import { discardClonedPaneLayouts } from '@/features/chat-space/panes/usePaneState'
import { SpaceNameDialog } from '@/features/chat-space/SpaceNameDialog'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { chatSpaceKeys, chatSpacesQuery } from '@/features/chat-space/queries'
import { createChatSpace } from '@/features/chat-space/chat-space-api'
import type { ChatSpaceDTO } from '@/shared/api/generated/contracts'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { PageLoading } from '@/shared/ui/feedback/PageLoading'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'

const renderers: Partial<PaneRenderers> = { vscode: VsCodePaneRenderer, thread: ThreadPaneRenderer }
const account = (hasUnsentContent: boolean) => <AccountMenu hasUnsentContent={hasUnsentContent} />
const pathToSpace = (id: string) => `/spaces/${id}`

function IdePaneScope({ children, guards, remove }: { children: ReactNode; guards: Map<string, () => Promise<boolean>>; remove: (id: string) => void }) {
  const register = useCallback((id: string, guard: () => Promise<boolean>) => {
    guards.set(id, guard)
    return () => { if (guards.get(id) === guard) guards.delete(id) }
  }, [guards])
  return <IdePaneCloseContext.Provider value={{ register, remove }}>{children}</IdePaneCloseContext.Provider>
}

function ChatSpacePage(props: Omit<ChatSpaceShellProps, 'renderers' | 'account' | 'status' | 'environments' | 'closeView' | 'wrapPanes' | 'initialIdePane'>) {
  const location = useLocation()
  const navigate = useNavigate()
  const [initialTab] = useState(() => {
    const intent = parseIdeTabIntent(location.hash)
    if (!intent) return undefined
    const target: VsCodeTarget = { kind: 'vscode', environmentId: intent.environmentId, viewId: createUuid() }
    return { target, directory: intent.directory, hash: location.hash }
  })
  const consume = useCallback(() => {
    void navigate({ pathname: location.pathname, search: location.search }, { replace: true, state: location.state })
  }, [location.pathname, location.search, location.state, navigate])
  const initialIdePane = initialTab && initialTab.hash === location.hash ? { target: initialTab.target, consume } : undefined
  const parent = useQueryClient()
  // All pane queries (including domain-scoped snapshots and signed URLs) share this lifetime.
  // A late result can never populate the next account/ChatSpace's client.
  const [client] = useState(() => new QueryClient({ defaultOptions: parent.getDefaultOptions() }))
  useLayoutEffect(() => () => client.clear(), [client])
  const [guards] = useState(() => new Map<string, () => Promise<boolean>>())
  const closeView = (id: string) => guards.get(id)?.() ?? Promise.resolve(false)
  return <QueryClientProvider client={client}>
    <IdeWorkspaceProvider userId={props.userId} chatSpaceId={props.space.id} verifyingAccess={props.verifyingAccess} initialTab={initialTab}>
      <ChatSpaceShell {...props} initialIdePane={initialIdePane} renderers={renderers} account={account} status={StatusPanel} environments={SpaceEnvironments} closeView={closeView}
        wrapPanes={(content, remove) => <IdePaneScope guards={guards} remove={remove}>{content}</IdePaneScope>} />
    </IdeWorkspaceProvider>
  </QueryClientProvider>
}

export function ChatSpaceRoute() {
  const { user, expired } = useAccount()
  return user && <IdeBrowserSessionProvider key={user.id} userId={user.id} onClone={() => discardClonedPaneLayouts(user.id)}>
    <ChatSpaceAccess userId={user.id} expired={Boolean(expired)} />
  </IdeBrowserSessionProvider>
}

function ChatSpaceAccess({ userId, expired }: { userId: string; expired: boolean }) {
  const { t } = useI18n()
  const { spaceId } = useParams()
  const location = useLocation()
  const navigate = useNavigate()
  const notice = (location.state as { spaceNotice?: 'chatSpace.accessLost' | 'chatSpace.spaceArchived' } | null)?.spaceNotice
  const [creating, setCreating] = useState(false)
  const query = useQueryClient()
  const { data: spaces, refetch } = useQuery({ ...chatSpacesQuery(userId), enabled: false })
  // Verification status also tracks visibility and expiry gates that the query cache does not model.
  const [status, setStatus] = useState<'checking' | 'ready' | 'failed'>('checking')
  const [showArchived, setShowArchived] = useState(false)
  const sequence = useRef(0)
  const refreshMembership = useCallback(async () => {
    if (expired) return
    const check = sequence.current + 1
    sequence.current = check
    setStatus('checking')
    // Only the latest successful read can authorize a ChatSpace, not the shared query cache.
    await query.cancelQueries({ queryKey: chatSpaceKeys.spaces(userId), exact: true })
    if (check !== sequence.current) return
    try {
      const { data } = await refetch({ throwOnError: true })
      if (check === sequence.current && data) {
        setStatus(document.visibilityState === 'visible' ? 'ready' : 'checking')
      }
    } catch {
      // Keep an open editor mounted but hidden until access can be verified again.
      if (check === sequence.current) setStatus('failed')
    }
  }, [expired, query, refetch, userId])
  useResourceSync({ kind: 'chat-spaces' }, { sync: refreshMembership, syncOn: name => name === 'changed' })
  useLayoutEffect(() => {
    sequence.current += 1
    if (expired) {
      setShowArchived(false)
      setStatus('checking')
      void query.cancelQueries({ queryKey: chatSpaceKeys.spaces(userId), exact: true })
      return () => { sequence.current += 1 }
    }
    setStatus('checking')
    void refreshMembership()
    return () => { sequence.current += 1 }
  }, [expired, query, refreshMembership, userId])
  useEffect(() => {
    function onVisibilityChange() {
      if (document.visibilityState === 'visible') void refreshMembership()
      else setStatus('checking')
    }
    document.addEventListener('visibilitychange', onVisibilityChange)
    return () => { document.removeEventListener('visibilitychange', onVisibilityChange) }
  }, [refreshMembership])
  const checking = expired || status !== 'ready'
  const storageKey = scopedStorageKey(`chat-space-last-active:${userId}`)
  const settings = <Link className="btn-primary" to="/settings/preferences">{t('chatSpace.settings')}</Link>
  const verification = status === 'failed'
    ? <StateBlock tone="danger" title={t('chatSpace.unavailable')} action={<>
      <Button onClick={() => void refreshMembership()}>{t('shared.retry')}</Button>
      {!spaces && settings}
    </>} />
    : <PageLoading label={t('chatSpace.loading')} />
  function content() {
    if (!spaces) return verification
    if (spaceId) {
      return <>{checking && verification}<ChatSpaceSelection key={spaceId} id={spaceId} userId={userId} storageKey={storageKey}
        spaces={spaces} onAccessLost={refreshMembership} verifyingAccess={checking} openCreate={() => setCreating(true)}
        unavailable={<StateBlock tone="danger" title={t('chatSpace.unavailable')} action={<Link to="/">{t('chatSpace.spaces')}</Link>} />} /></>
    }
    if (checking) return verification
    const active = spaces.filter(space => space.archivedAt == null)
    let recent: string | null = null
    try { recent = localStorage.getItem(storageKey) } catch { /* Storage may be unavailable. */ }
    const next = active.find(space => space.id === recent) ?? active[0]
    if (next) return <Navigate to={pathToSpace(next.id)} replace state={location.state} />
    return <StateBlock title={t(spaces.length ? 'chatSpace.noActive' : 'chatSpace.noSpace')} action={<>
      <AccountMenu hasUnsentContent={false} />
      <Button onClick={() => setCreating(true)}>{t('chatSpace.newSpace')}</Button>
      {settings}
      {spaces.length > 0 && <Button aria-expanded={showArchived} onClick={() => setShowArchived(!showArchived)}>{t('chatSpace.archived')}</Button>}
      {showArchived && spaces.map(space => <Link key={space.id} to={pathToSpace(space.id)}>{space.title}</Link>)}
    </>} />
  }
  return <>{content()}
    {!expired && creating && <SpaceNameDialog close={() => setCreating(false)} save={async title => {
      const space = await createChatSpace({ title })
      await refreshMembership()
      void navigate(pathToSpace(space.id))
    }} />}
    {!checking && notice && (spaceId || !spaces?.some(space => space.archivedAt == null)) &&
      <Dialog title={t(notice)} onClose={() => { void navigate(location.pathname, { replace: true, state: null }) }}>{null}</Dialog>}
  </>
}

function ChatSpaceSelection({ id, userId, storageKey, spaces, unavailable, verifyingAccess, onAccessLost, openCreate }: {
  id: string; userId: string; storageKey: string; spaces: ChatSpaceDTO[]; unavailable: ReactNode
  verifyingAccess: boolean; onAccessLost: () => Promise<void>; openCreate: () => void
}) {
  const location = useLocation()
  const navigate = useNavigate()
  const current = isCanonicalPositiveSigned64(id) ? spaces.find(space => space.id === id) : undefined
  const [listed, setListed] = useState<'active' | 'archived'>()
  if (current && !verifyingAccess && (!listed || (listed === 'archived' && current.archivedAt == null))) {
    setListed(current.archivedAt == null ? 'active' : 'archived')
  }
  const [rejected, setRejected] = useState(false)
  const lost = useCallback(() => { setRejected(true); void onAccessLost() }, [onAccessLost])
  useEffect(() => {
    if (current && current.archivedAt == null && !verifyingAccess && !rejected) {
      try { localStorage.setItem(storageKey, current.id) } catch { /* Storage may be unavailable. */ }
    }
  }, [current, rejected, storageKey, verifyingAccess])
  // A space this account cannot open falls back to its own default space, which cannot be archived.
  const home = spaces.find(space => space.defaultForUserId === userId)
  const fallback = home && home.id !== id ? pathToSpace(home.id) : '/'
  if (!verifyingAccess && !current) {
    return <Navigate to={fallback} replace state={listed ? { spaceNotice: 'chatSpace.accessLost' } : null} />
  }
  if (!verifyingAccess && listed === 'active' && current?.archivedAt != null) {
    return <Navigate to={fallback} replace state={{ spaceNotice: 'chatSpace.spaceArchived' }} />
  }
  if (verifyingAccess && (!listed || rejected)) return null
  if (!current || rejected) return unavailable
  return <ChatSpacePage userId={userId} space={current} spaces={spaces} verifyingAccess={verifyingAccess} onAccessLost={lost}
    openCreateSpace={openCreate} refreshSpaces={onAccessLost}
    selectSpace={id => { void navigate(pathToSpace(id)) }}
    goToSettings={() => { void navigate('/settings/preferences', { state: { from: `${location.pathname}${location.search}${location.hash}` } }) }}
    link={{ search: location.search, consume: () => { void navigate({ pathname: location.pathname, hash: location.hash }, { replace: true }) } }} />
}
