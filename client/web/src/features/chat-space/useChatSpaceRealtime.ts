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

/** ChatSpace metadata remains a separate resource; the directory is projected from its tree stream. */
export function useChatSpaceRealtime(spaceId: string, onAccessLost?: () => void) {
  const query = useQueryClient()
  const events = useApplicationEvents()
  const treeResource = { kind: 'chat-space-tree', id: spaceId } as const
  const cursorRef = useRef<{ spaceId: string; cursor?: string }>({ spaceId })
  const restartingRef = useRef(false)
  const snapshotRecoveryRef = useRef<SnapshotRecovery | undefined>(undefined)
  const missedThroughRef = useRef<string | undefined>(undefined)
  const accessLostRef = useRef(false)
  const [snapshotRecoveryFailed, setSnapshotRecoveryFailed] = useState(false)
  const [snapshotRecoveryLoading, setSnapshotRecoveryLoading] = useState(false)
  const reportAccessLost = () => {
    if (accessLostRef.current) return
    accessLostRef.current = true
    snapshotRecoveryRef.current?.controller.abort()
    onAccessLost?.()
  }
  useEffect(() => {
    cursorRef.current = { spaceId }
    restartingRef.current = false
    accessLostRef.current = false
    missedThroughRef.current = undefined
    setSnapshotRecoveryFailed(false)
    setSnapshotRecoveryLoading(false)
    return () => {
      snapshotRecoveryRef.current?.controller.abort()
      snapshotRecoveryRef.current = undefined
    }
  }, [spaceId])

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

  const restartTree = useCallback(() => {
    if (restartingRef.current) return
    restartingRef.current = true
    events.restartResource({ kind: 'chat-space-tree', id: spaceId })
  }, [events, spaceId])
  const saveSnapshot = useCallback((snapshot: ChatSpaceTreeDTO, cursor: string, allowOlder = restartingRef.current) => {
    const cached = query.getQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId))
    const current = cursorRef.current.spaceId === spaceId ? cursorRef.current.cursor ?? cached?.treeVersion : cached?.treeVersion
    if (!allowOlder && current != null && BigInt(cursor) < BigInt(current)) return
    cursorRef.current = { spaceId, cursor }
    restartingRef.current = false
    query.setQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId), snapshot)
  }, [query, spaceId])
  const recoverSnapshot = useCallback(function recoverSnapshot() {
    if (snapshotRecoveryRef.current != null) return
    const recovery: SnapshotRecovery = {
      controller: new AbortController(), through: missedThroughRef.current, needsFollowUp: false,
    }
    snapshotRecoveryRef.current = recovery
    setSnapshotRecoveryLoading(true)
    const { signal } = recovery.controller
    void getChatSpaceTree(spaceId, signal).then(snapshot => {
      if (signal.aborted) return
      saveSnapshot(snapshot, snapshot.treeVersion, false)
      missedThroughRef.current = undefined
      setSnapshotRecoveryFailed(false)
      if (recovery.through != null && BigInt(snapshot.treeVersion) < BigInt(recovery.through)) restartTree()
    }, error => {
      if (!signal.aborted) {
        console.error('ChatSpace tree snapshot recovery failed', error)
        missedThroughRef.current = recovery.through
        setSnapshotRecoveryFailed(true)
      }
    }).finally(() => {
      if (snapshotRecoveryRef.current !== recovery) return
      snapshotRecoveryRef.current = undefined
      if (!signal.aborted && recovery.needsFollowUp) recoverSnapshot()
      else setSnapshotRecoveryLoading(false)
    })
  }, [spaceId, saveSnapshot, restartTree])

  useResourceSync(treeResource, {
    sync: () => undefined,
    syncOnSubscribed: false,
    getAfterTreeVersion: () => {
      if (cursorRef.current.spaceId === spaceId && cursorRef.current.cursor != null) return cursorRef.current.cursor
      const cached = query.getQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId))
      if (cached != null) cursorRef.current = { spaceId, cursor: cached.treeVersion }
      return cached?.treeVersion
    },
    onEvent: (name, data, cursor) => {
      if (name === 'snapshot' && cursor != null) {
        snapshotRecoveryRef.current?.controller.abort()
        saveSnapshot(data as ChatSpaceTreeDTO, cursor)
        missedThroughRef.current = undefined
        setSnapshotRecoveryFailed(false)
      } else if (name === 'delta' && cursor != null) {
        const recovery = snapshotRecoveryRef.current
        if (recovery != null && !recovery.controller.signal.aborted) {
          recovery.through = cursor
          return
        }
        if (restartingRef.current) return
        const delta = data as ChatSpaceTreeDelta
        const current = query.getQueryData<ChatSpaceTreeDTO>(chatSpaceKeys.tree(spaceId))
        const currentCursor = cursorRef.current.spaceId === spaceId ? cursorRef.current.cursor : undefined
        if (currentCursor != null && BigInt(cursor) <= BigInt(currentCursor)) return
        if (current == null || currentCursor == null || delta.fromCursor !== currentCursor) {
          restartTree()
          return
        }
        cursorRef.current = { spaceId, cursor }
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
    },
  })
  return { snapshotRecoveryFailed, snapshotRecoveryLoading, retrySnapshotRecovery: recoverSnapshot }
}
