import { useCallback, useEffect, useRef, useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { ApiError, isNotFoundError } from '@/shared/api/client'
import { useApplicationEvents } from '@/platform/app-events'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import type { ChatSpaceTreeDelta, ChatSpaceTreeSnapshot } from '@/platform/app-events/chat-space-protocol'
import { chatSpaceKeys } from './queries'
import { applyChatSpaceTreeDelta } from './chat-space-tree-query'
import { getChatSpaceTree } from './chat-space-api'

type SnapshotRecovery = { controller: AbortController; needsFollowUp: boolean }
type RecoveryStatus = 'idle' | 'failed' | 'retrying'

/** ChatSpace metadata remains a separate resource; the directory is projected from its tree stream. */
export function useChatSpaceRealtime(spaceId: string, onAccessLost?: () => void) {
  const query = useQueryClient()
  const events = useApplicationEvents()
  const treeResource = { kind: 'chat-space-tree', id: spaceId } as const
  const mode = useRef<'awaiting' | 'live' | 'http'>('awaiting')
  const snapshotRecoveryRef = useRef<SnapshotRecovery | undefined>(undefined)
  const accessLostRef = useRef(false)
  const [recoveryStatus, setRecoveryStatus] = useState<RecoveryStatus>('idle')
  const resetSubscription = useCallback(() => {
    mode.current = 'awaiting'
    snapshotRecoveryRef.current?.controller.abort()
    snapshotRecoveryRef.current = undefined
  }, [])
  const clearTree = () => query.resetQueries({ queryKey: chatSpaceKeys.tree(spaceId), exact: true })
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
    queryKey: chatSpaceKeys.space(spaceId),
    predicate: ({ queryKey }) => queryKey[3] !== 'trash' && queryKey[3] !== 'tree',
  })
  useResourceSync({ kind: 'chat-space', id: spaceId }, {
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
    events.restartResource({ kind: 'chat-space-tree', id: spaceId })
  }, [events, resetSubscription, spaceId])
  const saveSnapshot = ({ groups, sessions }: ChatSpaceTreeSnapshot) => {
    query.setQueryData<ChatSpaceTreeSnapshot>(chatSpaceKeys.tree(spaceId), { groups, sessions })
  }
  const recoverSnapshot = () => {
    if (snapshotRecoveryRef.current != null || accessLostRef.current) return
    const recovery: SnapshotRecovery = { controller: new AbortController(), needsFollowUp: false }
    snapshotRecoveryRef.current = recovery
    void getChatSpaceTree(spaceId, recovery.controller.signal).then(snapshot => {
      if (snapshotRecoveryRef.current !== recovery) return
      if (!recovery.needsFollowUp) {
        saveSnapshot(snapshot)
        setRecoveryStatus('idle')
      }
    }, error => {
      if (snapshotRecoveryRef.current !== recovery) return
      if (isNotFoundError(error) || (error instanceof ApiError && (error.status === 401 || error.status === 403))) reportAccessLost()
      else {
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

  useResourceSync(treeResource, {
    sync: () => undefined,
    syncOnSubscribed: false,
    onSubscriptionReset: resetSubscription,
    onEvent: (name, data) => {
      if (accessLostRef.current) return
      if (name === 'snapshot' && mode.current === 'awaiting') {
        mode.current = 'live'
        saveSnapshot(data as ChatSpaceTreeSnapshot)
        setRecoveryStatus('idle')
      } else if (name === 'delta' && mode.current !== 'http') {
        const key = chatSpaceKeys.tree(spaceId)
        const current = query.getQueryData<ChatSpaceTreeSnapshot>(key)
        if (mode.current !== 'live' || current == null) {
          restartTree()
          return
        }
        query.setQueryData(key, applyChatSpaceTreeDelta(current, data as ChatSpaceTreeDelta))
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

/** Mount only for the open Owner trash panel. Its cache must not outlive access. */
export function useChatSpaceTrashRealtime(spaceId: string, enabled: boolean, onAccessLost: () => void) {
  const query = useQueryClient()
  useEffect(() => {
    if (!enabled) return
    return () => query.removeQueries({ queryKey: [...chatSpaceKeys.space(spaceId), 'trash'] })
  }, [enabled, query, spaceId])
  useResourceSync(enabled ? { kind: 'chat-space-trash', id: spaceId } : null, {
    sync: () => query.invalidateQueries({ queryKey: [...chatSpaceKeys.space(spaceId), 'trash'] }),
    syncOn: name => name === 'changed',
    onError: () => {
      query.removeQueries({ queryKey: [...chatSpaceKeys.space(spaceId), 'trash'] })
      onAccessLost()
    },
  })
}
