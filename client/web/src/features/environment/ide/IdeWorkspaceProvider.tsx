import { useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState, type PropsWithChildren } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useApplicationEventConnectionState } from '@/platform/app-events'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { createUuid, isCanonicalUuid } from '@/shared/lib/uuid'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { listChatSpaceEnvironments } from '@/features/chat-space/chat-space-api'
import { useEnvironmentStatusRecheck } from '@/features/environment/useEnvironmentStatusRecheck'
import { IdeBrowserContext, IdeWorkspaceContext, type VsCodeTarget } from './ide-workspace-context'
import { loadIdeSession } from './ide-session-state'
import { useIdeClaimReconciliation } from './useIdeClaimReconciliation'
import { isBoundToConnection } from './ide-view-state'
import { openIdeAttachment } from './environment-ide-service'

type WorkspaceProps = PropsWithChildren<{ userId: string; chatSpaceId: string; verifyingAccess?: boolean }>

export function IdeWorkspaceProvider(props: WorkspaceProps) {
  const browser = useContext(IdeBrowserContext)
  if (browser == null) throw new Error('IdeBrowserSessionProvider is required')
  if (browser.session.status === 'initializing') return null
  return <SpaceIdeWorkspace {...props} browser={browser} />
}

function SpaceIdeWorkspace({ children, userId, chatSpaceId, verifyingAccess = false, browser }: WorkspaceProps & {
  browser: NonNullable<React.ContextType<typeof IdeBrowserContext>>
}) {
  const { session, storage, observeLifecycle } = browser
  const [initial] = useState(() => {
    const saved = loadIdeSession(userId, storage)
    return {
      ...saved,
      recoveryError: browser.initial.recoveryError || saved.recoveryError,
      recoveryByView: saved.browserSessionId === session.browserSessionId
        ? Object.fromEntries(Object.entries(saved.recoveryByView).filter(([, view]) => view.chatSpaceId === chatSpaceId))
        : {},
    }
  })
  const queryClient = useQueryClient()
  const connectionState = useApplicationEventConnectionState()
  const [storageUnavailable, setStorageUnavailable] = useState(false)
  const [newTargets] = useState(() => new WeakMap<VsCodeTarget, { directory?: string }>())
  const callbacks = useRef<{
    reconcileEnvironments: (available: Set<string>) => void
    suspend: () => void
    restore: () => void
  } | null>(null)
  const queryKey = useMemo(() => [...chatSpaceKeys.space(chatSpaceId), 'environments'], [chatSpaceId])
  const query = useQuery({ queryKey, queryFn: ({ signal }) => listChatSpaceEnvironments(chatSpaceId, signal) })
  const invalidate = useCallback(() => {
    void queryClient.invalidateQueries({ queryKey })
  }, [queryClient, queryKey])
  useResourceSync({ kind: 'environments' }, { sync: invalidate, syncOn: (name) => name === 'changed' })
  useResourceSync({ kind: 'chat-space', id: chatSpaceId }, { sync: invalidate, syncOn: (name) => name === 'changed' })
  const environments = useMemo(() => [...(query.data ?? [])].sort((a, b) => a.name.localeCompare(b.name)), [query.data])
  useEnvironmentStatusRecheck(environments, invalidate)
  const environmentMap = useMemo(() => new Map(environments.map((environment) => [environment.id, environment])), [environments])
  const currentEnvironments = useRef(environmentMap)
  useLayoutEffect(() => { currentEnvironments.current = verifyingAccess ? new Map() : environmentMap }, [environmentMap, verifyingAccess])
  const getEnvironmentMap = useCallback(() => currentEnvironments.current, [])
  const claim = useIdeClaimReconciliation({
    userId, chatSpaceId, storage, initial, session, getEnvironmentMap, onStorageStatusChange: setStorageUnavailable,
  })
  useLayoutEffect(() => {
    callbacks.current = {
      restore: claim.restoreUsage, suspend: claim.withdrawUsage, reconcileEnvironments: claim.reconcileEnvironments,
    }
  })
  useLayoutEffect(() => {
    callbacks.current?.restore()
    const stop = observeLifecycle({
      restore: () => callbacks.current?.restore(),
      suspend: () => callbacks.current?.suspend(),
    })
    return () => {
      stop()
      callbacks.current?.suspend()
    }
  }, [observeLifecycle])
  useEffect(() => {
    if (!verifyingAccess && query.isSuccess) callbacks.current?.reconcileEnvironments(new Set(environmentMap.keys()))
  }, [query.isSuccess, query.dataUpdatedAt, environmentMap, verifyingAccess])

  function resolveTarget(environmentId: string, directory?: string): VsCodeTarget | null {
    const environment = currentEnvironments.current.get(environmentId)
    if (initial.recoveryError || !environment?.ready) return null
    const target: VsCodeTarget = { kind: 'vscode', environmentId, viewId: createUuid() }
    newTargets.set(target, { directory })
    return target
  }

  function ensureTarget(target: VsCodeTarget): void {
    const newView = newTargets.get(target)
    newTargets.delete(target)
    claim.ensureView(target.environmentId, target.viewId, newView)
  }

  function attachmentView(environmentId: string) {
    const environment = currentEnvironments.current.get(environmentId)
    const identity = claim.identity
    if (initial.recoveryError || identity == null || !environment?.ready) return undefined
    return Object.values(claim.viewsRef.current).find((view) => (
      view.environmentId === environmentId && !view.closeInFlight && view.bindingEpoch != null
      && view.daemonInstanceId != null && isBoundToConnection(view, identity.eventNodeId, identity.connectionId)
    ))
  }

  async function openAttachment(environmentId: string, sessionId: string, resourceId: string) {
    const view = attachmentView(environmentId)
    if (view == null || !isCanonicalUuid(sessionId) || !isCanonicalUuid(resourceId)) {
      throw new Error('IDE view is not ready for this attachment')
    }
    await openIdeAttachment(environmentId, view.viewId, sessionId, resourceId, {
      browserSessionId: session.browserSessionId,
      bindingEpoch: view.bindingEpoch!,
      expectedDaemonInstanceId: view.daemonInstanceId!,
    })
  }

  return (
    <IdeWorkspaceContext.Provider value={{
      ...claim, environments, resolveTarget, ensureTarget, openAttachment, canOpenAttachment: (id) => attachmentView(id) != null,
      connectionState, sessionStatus: session.status, recoveryError: initial.recoveryError,
      storageUnavailable: storageUnavailable || (!session.sessionSaved && !initial.recoveryError),
    }}>
      {children}
    </IdeWorkspaceContext.Provider>
  )
}
