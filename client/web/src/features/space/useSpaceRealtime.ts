import { useCallback, useEffect, useRef, useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { ApiError, isNotFoundError } from '@/shared/api/client'
import { useApplicationEvents } from '@/platform/app-events'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import type { SpaceTreeDelta, SpaceTreeSnapshot } from '@/platform/app-events/space-protocol'
import { spaceKeys } from './queries'
import { applySpaceTreeDelta } from './space-tree-query'
import { getSpaceTree } from './space-api'

type SnapshotRecovery = { controller: AbortController; needsFollowUp: boolean }
type RecoveryStatus = 'idle' | 'failed' | 'retrying'

/** Space metadata remains a separate resource; the directory is projected from its tree stream. */
export function useSpaceRealtime(spaceId: string, onAccessLost?: () => void) {
  const query = useQueryClient()
  const events = useApplicationEvents()
  const treeResource = { kind: 'space-tree', id: spaceId } as const
  const mode = useRef<'awaiting' | 'live' | 'http'>('awaiting')
  const snapshotRecoveryRef = useRef<SnapshotRecovery | undefined>(undefined)
  const accessLostRef = useRef(false)
  const [recoveryStatus, setRecoveryStatus] = useState<RecoveryStatus>('idle')
  const resetSubscription = useCallback(() => {
    mode.current = 'awaiting'
    snapshotRecoveryRef.current?.controller.abort()
    snapshotRecoveryRef.current = undefined
  }, [])
  const clearTree = () => query.resetQueries({ queryKey: spaceKeys.tree(spaceId), exact: true })
  const reportAccessLost = () => {
    if (accessLostRef.current) return
    accessLostRef.current = true
    resetSubscription()
    void clearTree()
    onAccessLost?.()
  }
  useEffect(() => {
    accessLostRef.current = false
    setRecoveryStatus('idle')
    return resetSubscription
  }, [resetSubscription, spaceId])

  const invalidateMetadata = () => query.invalidateQueries({
    queryKey: spaceKeys.space(spaceId),
    predicate: ({ queryKey }) => queryKey[3] !== 'tree',
  })
  useResourceSync({ kind: 'space', id: spaceId }, {
    sync: invalidateMetadata,
    syncOn: name => name === 'changed',
    onError: code => {
      if (code === 'RESOURCE_NOT_FOUND') reportAccessLost()
      else void invalidateMetadata()
    },
  })

  const restartTree = useCallback(() => {
    if (accessLostRef.current) return
    resetSubscription()
    events.restartResource({ kind: 'space-tree', id: spaceId })
  }, [events, resetSubscription, spaceId])
  const saveSnapshot = ({ folders, sessions }: SpaceTreeSnapshot) => {
    query.setQueryData<SpaceTreeSnapshot>(spaceKeys.tree(spaceId), { folders, sessions })
  }
  const recoverSnapshot = () => {
    if (snapshotRecoveryRef.current != null || accessLostRef.current) return
    const recovery: SnapshotRecovery = { controller: new AbortController(), needsFollowUp: false }
    snapshotRecoveryRef.current = recovery
    void getSpaceTree(spaceId, recovery.controller.signal).then(snapshot => {
      if (snapshotRecoveryRef.current !== recovery) return
      if (!recovery.needsFollowUp) {
        saveSnapshot(snapshot)
        setRecoveryStatus('idle')
      }
    }, error => {
      if (snapshotRecoveryRef.current !== recovery) return
      if (error instanceof ApiError && error.status === 401 && error.reason === 'NOT_AUTHENTICATED') {
        // Re-login and membership verification gate the workbench; this is not a revocation.
        resetSubscription()
        void clearTree()
      } else if (isNotFoundError(error) || (error instanceof ApiError && (error.status === 401 || error.status === 403))) {
        reportAccessLost()
      } else {
        void clearTree()
        setRecoveryStatus('failed')
      }
    }).finally(() => {
      if (snapshotRecoveryRef.current !== recovery) return
      snapshotRecoveryRef.current = undefined
      if (recovery.needsFollowUp) recoverSnapshot()
    })
  }
  const retrySnapshotRecovery = useCallback(() => {
    setRecoveryStatus('retrying')
    restartTree()
  }, [restartTree])

  // Subscribe before the directory: the server sends changed immediately after each
  // assets ACK, so the following tree projection already includes that hint.
  const initialAssetHint = useRef(false)
  useResourceSync({ kind: 'assets' }, {
    sync: () => undefined,
    onSubscribed: () => { initialAssetHint.current = true },
    onEvent: name => {
      if (name !== 'changed') return
      const coveredByBaseline = initialAssetHint.current && mode.current === 'awaiting'
      initialAssetHint.current = false
      if (!coveredByBaseline) restartTree()
    },
    onResync: restartTree,
  })
  // A shared subscription replays only its ACK synchronously during registration.
  // Clear that marker before any wire events, even while the tree is still pending.
  useEffect(() => { initialAssetHint.current = false }, [events])
  useResourceSync(treeResource, {
    sync: () => undefined,
    syncOnSubscribed: false,
    onSubscriptionReset: resetSubscription,
    onEvent: (name, data) => {
      if (accessLostRef.current) return
      if (name === 'snapshot' && mode.current === 'awaiting') {
        mode.current = 'live'
        saveSnapshot(data as SpaceTreeSnapshot)
        setRecoveryStatus('idle')
      } else if (name === 'delta' && mode.current !== 'http') {
        const key = spaceKeys.tree(spaceId)
        const current = query.getQueryData<SpaceTreeSnapshot>(key)
        if (mode.current !== 'live' || current == null) {
          restartTree()
          return
        }
        query.setQueryData(key, applySpaceTreeDelta(current, data as SpaceTreeDelta))
      }
    },
    onResync: () => {
      void clearTree()
      restartTree()
    },
    onSnapshotRef: () => {
      mode.current = 'http'
      const recovery = snapshotRecoveryRef.current
      if (recovery != null) recovery.needsFollowUp = true
      else recoverSnapshot()
    },
    onError: code => {
      if (code === 'RESOURCE_NOT_FOUND') reportAccessLost()
      else {
        void clearTree()
        setRecoveryStatus('failed')
      }
    },
  })
  return {
    snapshotRecoveryFailed: recoveryStatus !== 'idle',
    snapshotRecoveryLoading: recoveryStatus === 'retrying',
    retrySnapshotRecovery,
    restartTree,
  }
}
