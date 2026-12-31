import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { QueryClient, QueryClientProvider, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useLocation, useNavigate, useParams } from 'react-router'
import { AccountMenu } from '@/features/account/AccountMenu'
import { useAccount } from '@/features/account/account-context'
import { SpaceEnvironments } from '@/features/environment/SpaceEnvironments'
import { IdePaneCloseContext } from '@/features/environment/ide/ide-pane-close'
import { IdeBrowserSessionProvider } from '@/features/environment/ide/IdeBrowserSessionProvider'
import { IdeWorkspaceProvider } from '@/features/environment/ide/IdeWorkspaceProvider'
import { parseIdeTabIntent } from '@/features/environment/ide/ide-tab-link'
import { scopedStorageKey } from '@/shared/deployment-scope'
import { VsCodePaneRenderer } from '@/features/environment/ide/VsCodePaneRenderer'
import { ThreadPaneRenderer } from '@/features/thread/space'
import { StatusPanel } from '@/features/thread/space/StatusPanel'
import { SpaceShell, type SpaceShellProps } from '@/features/space/SpaceShell'
import { createIdeTarget, type PaneRenderers } from '@/features/space/pane-target'
import { SpaceNameDialog } from '@/features/space/SpaceNameDialog'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { spaceKeys, spacesQuery } from '@/features/space/queries'
import { createSpace, listUsableEnvironments } from '@/features/space/space-api'
import { WorkbenchClients } from '@/platform/workbench-assets'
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

function SpacePage(props: Omit<SpaceShellProps, 'renderers' | 'account' | 'status' | 'environments' | 'closeView' | 'wrapPanes' | 'initialIdePane'>) {
  const location = useLocation()
  const navigate = useNavigate()
  const [initialTab] = useState(() => {
    const intent = parseIdeTabIntent(location.hash)
    if (!intent) return undefined
    return { target: createIdeTarget(intent.environmentId, intent.directory), hash: location.hash }
  })
  const consume = useCallback(() => {
    void navigate({ pathname: location.pathname, search: location.search }, { replace: true, state: location.state })
  }, [location.pathname, location.search, location.state, navigate])
  const initialIdePane = initialTab && initialTab.hash === location.hash ? { target: initialTab.target, consume } : undefined
  const parent = useQueryClient()
  // All pane queries (including domain-scoped snapshots and signed URLs) share this lifetime.
  // Space-scoped caches survive directory navigation, but never revocation.
  const [client] = useState(() => new QueryClient({ defaultOptions: parent.getDefaultOptions() }))
  const [clients] = useState(() => new Map<string, QueryClient>())
  const workbenchClients = useCallback(() => [client, ...clients.values()], [client, clients])
  useResourceSync({ kind: 'assets' }, {
    syncOn: name => name === 'changed',
    sync: async () => {
      await Promise.all(workbenchClients().map(cache => cache.invalidateQueries({
        predicate: ({ queryKey: [root, , , resource] }) =>
          root === 'workbench-assets' || root === 'ide-environments' || root === 'agents' || root === 'environments'
          || (root === 'spaces' && resource === 'environments'),
      })))
    },
  })
  useResourceSync({ kind: 'schedules' }, {
    syncOn: name => name === 'changed',
    sync: async () => {
      await Promise.all(workbenchClients().map(cache => cache.invalidateQueries({ queryKey: spaceKeys.schedules(props.userId) })))
    },
  })
  const spaceClient = (id: string) => {
    let scoped = clients.get(id)
    if (!scoped) {
      scoped = new QueryClient({ defaultOptions: parent.getDefaultOptions() })
      clients.set(id, scoped)
    }
    return scoped
  }
  useLayoutEffect(() => {
    for (const [id, scoped] of clients) {
      if (!props.spaces.some(space => space.id === id)) {
        scoped.clear()
        clients.delete(id)
      }
    }
  }, [clients, props.spaces])
  useLayoutEffect(() => () => {
    client.clear()
    clients.forEach(scoped => scoped.clear())
  }, [client, clients])
  const [guards] = useState(() => new Map<string, () => Promise<boolean>>())
  const closeView = (id: string) => guards.get(id)?.() ?? Promise.resolve(false)
  return <QueryClientProvider client={client}>
    <IdeWorkspaceProvider listUsableEnvironments={listUsableEnvironments} userId={props.userId} verifyingAccess={props.verifyingAccess}>
      <WorkbenchClients value={workbenchClients}>
        <SpaceShell {...props} spaceClient={spaceClient} initialIdePane={initialIdePane} renderers={renderers} account={account} status={StatusPanel} environments={SpaceEnvironments} closeView={closeView}
          wrapPanes={(content, remove) => <IdePaneScope guards={guards} remove={remove}>{content}</IdePaneScope>} />
      </WorkbenchClients>
    </IdeWorkspaceProvider>
  </QueryClientProvider>
}

export function SpaceRoute() {
  const { user, expired } = useAccount()
  return user && <IdeBrowserSessionProvider key={user.id} userId={user.id}>
    <SpaceAccess userId={user.id} expired={Boolean(expired)} />
  </IdeBrowserSessionProvider>
}

function SpaceAccess({ userId, expired }: { userId: string; expired: boolean }) {
  const { t } = useI18n()
  const { spaceId } = useParams()
  const location = useLocation()
  const navigate = useNavigate()
  const notice = (location.state as { spaceNotice?: 'space.accessLost' } | null)?.spaceNotice
  const [creating, setCreating] = useState(false)
  const query = useQueryClient()
  const { data: spaces, refetch } = useQuery({ ...spacesQuery(userId), enabled: false })
  // Verification status also tracks visibility and expiry gates that the query cache does not model.
  const [verified, setVerified] = useState(false)
  const [status, setStatus] = useState<'checking' | 'ready' | 'failed'>('checking')
  const sequence = useRef(0)
  const refreshMembership = useCallback(async () => {
    if (expired) return
    const check = sequence.current + 1
    sequence.current = check
    setStatus('checking')
    // Only the latest successful read can authorize a Space, not the shared query cache.
    await query.cancelQueries({ queryKey: spaceKeys.spaces(userId), exact: true })
    if (check !== sequence.current) return
    try {
      const { data } = await refetch({ throwOnError: true })
      if (check === sequence.current && data) {
        if (document.visibilityState === 'visible') setVerified(true)
        setStatus(document.visibilityState === 'visible' ? 'ready' : 'checking')
      }
    } catch {
      // Keep an open editor mounted but hidden until access can be verified again.
      if (check === sequence.current) setStatus('failed')
    }
  }, [expired, query, refetch, userId])
  useResourceSync({ kind: 'spaces' }, { sync: refreshMembership, syncOn: name => name === 'changed' })
  useLayoutEffect(() => {
    sequence.current += 1
    if (expired) {
      setStatus('checking')
      void query.cancelQueries({ queryKey: spaceKeys.spaces(userId), exact: true })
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
  const storageKey = scopedStorageKey(`space-last-active:${userId}`)
  const settings = <Link className="btn-primary" to="/settings/preferences">{t('space.settings')}</Link>
  const verification = status === 'failed'
    ? <StateBlock tone="danger" title={t('space.unavailable')} action={<>
      <Button onClick={() => void refreshMembership()}>{t('shared.retry')}</Button>
      {!spaces && settings}
    </>} />
    : <PageLoading label={t('space.loading')} />
  const current = spaces?.find(space => space.id === spaceId)
  const last = useRef<string | undefined>(undefined)
  useEffect(() => {
    if (checking || !spaces) return
    if (current) {
      last.current = current.id
      try { localStorage.setItem(storageKey, current.id) } catch { /* Storage may be unavailable. */ }
      return
    }
    let recent: string | null = null
    try { recent = localStorage.getItem(storageKey) } catch { /* Storage may be unavailable. */ }
    const next = spaces.find(space => space.id === recent) ?? spaces[0]
    if (!next && !spaceId) return
    const lost = spaceId && last.current === spaceId
    last.current = undefined
    void navigate({ pathname: next ? pathToSpace(next.id) : '/', hash: location.hash,
      search: spaceId ? '' : location.search }, { replace: true, state: lost ? { spaceNotice: 'space.accessLost' } : null })
  }, [checking, current, location.hash, location.search, navigate, spaceId, spaces, storageKey])
  return <>{checking && verification}
    {verified && spaces && <SpacePage userId={userId} space={current} spaces={spaces} verifyingAccess={checking}
      onAccessLost={refreshMembership} openCreateSpace={() => setCreating(true)} refreshSpaces={refreshMembership}
      selectSpace={id => { void navigate(pathToSpace(id)) }}
      goToSettings={() => { void navigate('/settings/preferences', { state: { from: `${location.pathname}${location.search}${location.hash}` } }) }}
      link={{ search: location.search, consume: () => { void navigate({ pathname: location.pathname, hash: location.hash }, { replace: true }) } }} />}
    {!expired && creating && <SpaceNameDialog close={() => setCreating(false)} save={async title => {
      const space = await createSpace({ title })
      await refreshMembership()
      void navigate(pathToSpace(space.id))
    }} />}
    {!checking && notice &&
      <Dialog title={t(notice)} onClose={() => { void navigate(location.pathname, { replace: true, state: null }) }}>{null}</Dialog>}
  </>
}
