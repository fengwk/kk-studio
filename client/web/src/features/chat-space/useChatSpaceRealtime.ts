import { useCallback, useEffect, useRef, useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import type { ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { useApplicationEvents } from '@/platform/app-events'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import type { ChatSpaceTreeDelta } from '@/platform/app-events/chat-space-protocol'
import { chatSpaceKeys } from './queries'
import { applyChatSpaceTreeDelta } from './chat-space-tree-query'
import { getChatSpaceTree } from './chat-space-api'

type SnapshotRecovery = { controller: AbortController; through?: string; needsFollowUp: boolean }
type RecoveryStatus = 'idle' | 'failed' | 'retrying'

/** ChatSpace metadata remains a separate resource; the directory is projected from its tree stream. */
export function useChatSpaceRealtime(spaceId: string, onAccessLost?: () => void) {
  const query = useQueryClient()
  const events = useApplicationEvents()
  const treeResource = { kind: 'chat-space-tree', id: spaceId } as const
  const restartingRef = useRef(false)
  const awaitingRestartSnapshotRef = useRef(false)
  const restartBaseVersionRef = useRef<string | null | undefined>(undefined)
  const snapshotRecoveryRef = useRef<SnapshotRecovery | undefined>(undefined)
  const accessLostRef = useRef(false)
  const [recoveryStatus, setRecoveryStatus] = useState<RecoveryStatus>('idle')
  const abortSnapshotRecovery = useCallback(() => {
    snapshotRecoveryRef.current?.controller.abort()
    snapshotRecoveryRef.current = undefined
  }, [])
  const reportAccessLost = () => {
    if (accessLostRef.current) return
    accessLostRef.current = true
    abortSnapshotRecovery()
    onAccessLost?.()
  }
  useEffect(() => {
    restartingRef.current = false
    awaitingRestartSnapshotRef.current = false
    restartBaseVersionRef.current = undefined
    accessLostRef.current = false
    setRecoveryStatus('idle')
    return abortSnapshotRecovery
  }, [abortSnapshotRecovery, spaceId])

  const invalidateMetadata = () => query.invalidateQueries({
    queryKey: chatSpaceKeys.space(spaceId),
    predicate: ({ queryKey }) => queryKey.length !== chatSpaceKeys.tree(spaceId).length || queryKey[3] !== 'tree',
  })
  useResourceSync({ kind: 'chat-space', id: spaceId }, {
    sync: invalidateMetadata,
    syncOn: name => name === 'changed',
    onError: code => {
      if (code === 'RESOURCE_NOT_FOUND') reportAccessLost()
      else void invalidateMetadata()
    },
  })

  const restartBaseline = useCallback(() => {
    const cached = query.getQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId))
    restartingRef.current = true
    awaitingRestartSnapshotRef.current = true
    restartBaseVersionRef.current = cached?.treeVersion ?? null
    events.restartResource({ kind: 'chat-space-tree', id: spaceId })
  }, [events, query, spaceId])
  const restartTree = useCallback(() => {
    if (restartingRef.current) return
    restartBaseline()
  }, [restartBaseline])
  const saveSnapshot = useCallback((snapshot: ChatSpaceTreeDTO, cursor: string, allowOlder = awaitingRestartSnapshotRef.current) => {
    const cached = query.getQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId))
    if (cached != null && BigInt(cursor) < BigInt(cached.treeVersion)) {
      const canReplaceRestartBaseline = allowOlder && cached.treeVersion === restartBaseVersionRef.current
      if (!canReplaceRestartBaseline) return
    }
    restartingRef.current = false
    awaitingRestartSnapshotRef.current = false
    restartBaseVersionRef.current = undefined
    query.setQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId), snapshot)
  }, [query, spaceId])
  const recoverSnapshot = useCallback(function recoverSnapshot() {
    if (snapshotRecoveryRef.current != null) return
    const recovery: SnapshotRecovery = { controller: new AbortController(), needsFollowUp: false }
    snapshotRecoveryRef.current = recovery
    const { signal } = recovery.controller
    void getChatSpaceTree(spaceId, signal).then(snapshot => {
      if (signal.aborted) return
      saveSnapshot(snapshot, snapshot.treeVersion, false)
      setRecoveryStatus('idle')
      const latest = query.getQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId))
      if (recovery.through != null && BigInt(latest?.treeVersion ?? snapshot.treeVersion) < BigInt(recovery.through)) restartTree()
    }, error => {
      if (!signal.aborted) {
        console.error('ChatSpace tree snapshot recovery failed', error)
        restartingRef.current = false
        awaitingRestartSnapshotRef.current = false
        restartBaseVersionRef.current = undefined
        setRecoveryStatus('failed')
      }
    }).finally(() => {
      if (snapshotRecoveryRef.current !== recovery) return
      snapshotRecoveryRef.current = undefined
      if (!signal.aborted && recovery.needsFollowUp) recoverSnapshot()
    })
  }, [query, spaceId, saveSnapshot, restartTree])
  const retrySnapshotRecovery = useCallback(() => {
    abortSnapshotRecovery()
    setRecoveryStatus('retrying')
    restartBaseline()
  }, [abortSnapshotRecovery, restartBaseline])

  useResourceSync(treeResource, {
    sync: () => undefined,
    syncOnSubscribed: false,
    getAfterTreeVersion: () => query.getQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId))?.treeVersion,
    onSubscribed: () => {
      abortSnapshotRecovery()
      restartingRef.current = false
      setRecoveryStatus('idle')
    },
    onEvent: (name, data, cursor) => {
      if (name === 'snapshot' && cursor != null) {
        abortSnapshotRecovery()
        saveSnapshot(data as ChatSpaceTreeDTO, cursor)
        setRecoveryStatus('idle')
      } else if (name === 'delta' && cursor != null) {
        const recovery = snapshotRecoveryRef.current
        if (recovery != null && !recovery.controller.signal.aborted) {
          recovery.through = cursor
          return
        }
        if (restartingRef.current) return
        const delta = data as ChatSpaceTreeDelta
        const current = query.getQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId))
        const currentCursor = current?.treeVersion
        if (currentCursor != null && BigInt(cursor) <= BigInt(currentCursor)) return
        if (current == null || currentCursor == null || delta.fromCursor !== currentCursor) {
          restartTree()
          return
        }
        awaitingRestartSnapshotRef.current = false
        restartBaseVersionRef.current = undefined
        query.setQueryData(chatSpaceKeys.tree(spaceId), applyChatSpaceTreeDelta(current, delta, cursor))
      }
    },
    onResync: restartTree,
    onSnapshotRef: () => {
      const recovery = snapshotRecoveryRef.current
      if (recovery != null) recovery.needsFollowUp = true
      else recoverSnapshot()
    },
    onError: code => {
      if (code === 'RESOURCE_NOT_FOUND') reportAccessLost()
      else {
        abortSnapshotRecovery()
        restartingRef.current = false
        awaitingRestartSnapshotRef.current = false
        restartBaseVersionRef.current = undefined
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
