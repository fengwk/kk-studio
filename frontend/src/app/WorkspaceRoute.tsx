import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { QueryClient, QueryClientProvider, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, Navigate, useLocation, useNavigate, useParams } from 'react-router'
import { AccountMenu } from '@/features/account/AccountMenu'
import { useAccount } from '@/features/account/account-context'
import { CanvasWorkbench } from '@/features/canvas/CanvasWorkbench'
import { EnvironmentList } from '@/features/environment/ide/EnvironmentList'
import { IdePaneCloseContext } from '@/features/environment/ide/ide-pane-close'
import { IdeWorkspaceProvider } from '@/features/environment/ide/IdeWorkspaceProvider'
import { VsCodePaneRenderer } from '@/features/environment/ide/VsCodePaneRenderer'
import { DraftPaneRenderer, ThreadPaneRenderer } from '@/features/thread/workspace'
import { WorkspaceShell, type WorkspaceShellProps } from '@/features/workspace/WorkspaceShell'
import type { PaneRendererProps, PaneRenderers, PaneTarget } from '@/features/workspace/pane-target'
import { workspaceKeys } from '@/features/workspace/queries'
import { listWorkspaces } from '@/features/workspace/workspace-api'
import type { WorkspaceDTO } from '@/shared/api/generated/contracts'
import { useResourceSync } from '@/shared/app-events/useResourceSync'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'

function CanvasPane({ target }: PaneRendererProps<Extract<PaneTarget, { kind: 'canvas' }>>) {
  const { user } = useAccount()
  if (!user) return null
  return <CanvasWorkbench canvasId={target.canvasId} viewSlot={target.viewSlot} userId={user.id} />
}
const renderers = { canvas: CanvasPane, vscode: VsCodePaneRenderer, thread: ThreadPaneRenderer, draft: DraftPaneRenderer } satisfies PaneRenderers
const account = (hasUnsentContent: boolean) => <AccountMenu hasUnsentContent={hasUnsentContent} />
const pathToWorkspace = (id: string) => `/workspaces/${id}`

function IdePaneScope({ children, guards, remove }: { children: ReactNode; guards: Map<string, () => Promise<boolean>>; remove: (id: string) => void }) {
  const register = useCallback((id: string, guard: () => Promise<boolean>) => {
    guards.set(id, guard)
    return () => { if (guards.get(id) === guard) guards.delete(id) }
  }, [guards])
  return <IdePaneCloseContext.Provider value={{ register, remove }}>{children}</IdePaneCloseContext.Provider>
}

function WorkspacePage(props: Omit<WorkspaceShellProps, 'renderers' | 'account' | 'environments' | 'closeView' | 'wrapPanes'>) {
  const parent = useQueryClient()
  // All pane queries (including domain-scoped snapshots and signed URLs) share this lifetime.
  // A late result can never populate the next account/workspace's client.
  const [client] = useState(() => new QueryClient({ defaultOptions: parent.getDefaultOptions() }))
  useLayoutEffect(() => () => client.clear(), [client])
  const [guards] = useState(() => new Map<string, () => Promise<boolean>>())
  const closeView = (id: string) => guards.get(id)?.() ?? Promise.resolve(false)
  return <QueryClientProvider client={client}>
    <IdeWorkspaceProvider userId={props.userId}>
      <WorkspaceShell {...props} renderers={renderers} account={account} environments={EnvironmentList} closeView={closeView}
        wrapPanes={(content, remove) => <IdePaneScope guards={guards} remove={remove}>{content}</IdePaneScope>} />
    </IdeWorkspaceProvider>
  </QueryClientProvider>
}

export function WorkspaceRoute() {
  const { user, expired } = useAccount()
  return user && <WorkspaceAccess key={user.id} userId={user.id} admin={user.role === 'ADMIN'} expired={Boolean(expired)} />
}

function WorkspaceAccess({ userId, admin, expired }: { userId: string; admin: boolean; expired: boolean }) {
  const { t } = useI18n()
  const { workspaceId } = useParams()
  const query = useQueryClient()
  const { refetch } = useQuery({
    queryKey: workspaceKeys.spaces(userId), queryFn: ({ signal }) => listWorkspaces(signal), enabled: false,
  })
  const [membership, setMembership] = useState<{ spaces?: WorkspaceDTO[]; status: 'checking' | 'ready' | 'failed' }>({ status: 'checking' })
  const [showArchived, setShowArchived] = useState(false)
  const sequence = useRef(0)
  const refreshMembership = useCallback(async () => {
    if (expired) return
    const check = sequence.current + 1
    sequence.current = check
    setMembership(previous => previous.status === 'checking' ? previous : { ...previous, status: 'checking' })
    // Only the latest successful read can authorize a workspace, not the shared query cache.
    await query.cancelQueries({ queryKey: workspaceKeys.spaces(userId), exact: true })
    if (check !== sequence.current) return
    try {
      const { data } = await refetch({ throwOnError: true })
      if (check === sequence.current && data) {
        setMembership({ spaces: data, status: document.visibilityState === 'visible' ? 'ready' : 'checking' })
      }
    } catch {
      // Keep an open editor mounted but hidden until access can be verified again.
      if (check === sequence.current) setMembership(previous => ({ ...previous, status: 'failed' }))
    }
  }, [expired, query, refetch, userId])
  useResourceSync({ kind: 'workspaces' }, { sync: refreshMembership, syncOn: name => name === 'changed' })
  useLayoutEffect(() => {
    sequence.current += 1
    if (expired) {
      setShowArchived(false)
      setMembership(previous => previous.status === 'checking' ? previous : { ...previous, status: 'checking' })
      void query.cancelQueries({ queryKey: workspaceKeys.spaces(userId), exact: true })
      return () => { sequence.current += 1 }
    }
    setMembership(previous => previous.status === 'checking' ? previous : { ...previous, status: 'checking' })
    void refreshMembership()
    return () => { sequence.current += 1 }
  }, [expired, query, refreshMembership, userId])
  useEffect(() => {
    function onVisibilityChange() {
      if (document.visibilityState === 'visible') void refreshMembership()
      else setMembership(previous => previous.status === 'checking' ? previous : { ...previous, status: 'checking' })
    }
    document.addEventListener('visibilitychange', onVisibilityChange)
    return () => { document.removeEventListener('visibilitychange', onVisibilityChange) }
  }, [refreshMembership])
  const { spaces, status } = membership
  const checking = expired || status !== 'ready'
  const storageKey = `workspace-last-active:${userId}`
  const settingsPath = admin ? '/settings/workspaces' : '/settings/preferences'
  const settings = <Link className="btn-primary" to={settingsPath}>{t('workspace.settings')}</Link>
  const verification = status === 'failed'
    ? <StateBlock tone="danger" title={t('workspace.unavailable')} action={<>
      <Button onClick={() => void refreshMembership()}>{t('shared.retry')}</Button>
      {!spaces && settings}
    </>} />
    : <StateBlock title={t('workspace.loading')} />
  if (!spaces) return verification
  if (workspaceId) {
    return <>{checking && verification}<WorkspaceSelection key={workspaceId} id={workspaceId} userId={userId} storageKey={storageKey}
      spaces={spaces} onAccessLost={refreshMembership} verifyingAccess={checking}
      unavailable={<StateBlock tone="danger" title={t('workspace.unavailable')} action={<Link to="/">{t('workspace.spaces')}</Link>} />} /></>
  }
  if (checking) return verification
  const active = spaces.filter(space => !space.archivedAt)
  let recent: string | null = null
  try { recent = localStorage.getItem(storageKey) } catch { /* Storage may be unavailable. */ }
  const next = active.find(space => space.id === recent) ?? active[0]
  if (next) return <Navigate to={pathToWorkspace(next.id)} replace />
  return <StateBlock title={t(spaces.length ? 'workspace.noActive' : 'workspace.noSpace')} action={<>
    <AccountMenu hasUnsentContent={false} />
    {settings}
    {spaces.length > 0 && <Button aria-expanded={showArchived} onClick={() => setShowArchived(!showArchived)}>{t('workspace.archived')}</Button>}
    {showArchived && spaces.map(space => <Link key={space.id} to={pathToWorkspace(space.id)}>{space.title}</Link>)}
  </>} />
}

function WorkspaceSelection({ id, userId, storageKey, spaces, unavailable, verifyingAccess, onAccessLost }: {
  id: string; userId: string; storageKey: string; spaces: WorkspaceDTO[]; unavailable: ReactNode
  verifyingAccess: boolean; onAccessLost: () => Promise<void>
}) {
  const location = useLocation()
  const navigate = useNavigate()
  const current = spaces.find(space => space.id === id)
  const [listed, setListed] = useState(false)
  if (current && !listed && !verifyingAccess) setListed(true)
  const [rejected, setRejected] = useState(false)
  const lost = useCallback(() => { setRejected(true); void onAccessLost() }, [onAccessLost])
  useEffect(() => {
    if (current && !current.archivedAt && !verifyingAccess) {
      try { localStorage.setItem(storageKey, current.id) } catch { /* Storage may be unavailable. */ }
    }
  }, [current, storageKey, verifyingAccess])
  if (!current && listed) return <Navigate to="/" replace />
  if (verifyingAccess && (!listed || rejected)) return null
  if (!current || rejected) return unavailable
  return <WorkspacePage userId={userId} space={current} spaces={spaces} verifyingAccess={verifyingAccess} onAccessLost={lost}
    selectSpace={id => { void navigate(pathToWorkspace(id)) }}
    openInteraction={(id, threadId) => { if (spaces.some(space => space.id === id)) void navigate({ pathname: pathToWorkspace(id), search: new URLSearchParams({ thread: threadId }).toString() }) }}
    goToSettings={() => { void navigate('/settings/preferences', { state: { from: `${location.pathname}${location.search}${location.hash}` } }) }}
    link={{ search: location.search, consume: () => { void navigate({ pathname: location.pathname, hash: location.hash }, { replace: true }) } }} />
}
