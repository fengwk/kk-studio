import { useCallback, useEffect, useRef } from 'react'
import type { QueryClient } from '@tanstack/react-query'
import type { CanvasNodeDraft } from '@/features/canvas/canvas-drafts'
import type { CanvasScope } from '@/features/canvas/canvas-controller-scope'
import { getEditingSessionId } from '@/features/canvas/canvas-editing-session'
import type { CanvasDraftAck } from '@/features/canvas/canvas-operation-storage'
import { compareCanvasRevisions } from '@/features/canvas/canvas-version'
import { groupFlowId } from '@/features/canvas/projection'
import { useCanvasVersionEvents } from '@/features/canvas/canvas-version-events'
import {
  CanvasCommandConflictError,
  CanvasCommandQueue,
  CanvasQueueBlockedError,
  type CanvasCommandRecoveryResult,
} from '@/features/canvas/command-queue'
import { useI18n } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import type {
  CanvasCommandDTO,
  CanvasConflictDTO,
  CanvasSnapshotDTO,
} from '@/shared/api/generated/contracts'

interface CommandQueueInput {
  scope: CanvasScope
  queryClient: QueryClient
  canvasId: string
  viewSlot: number
  userId: string
  snapshot: CanvasSnapshotDTO | undefined
  ackDurableDraftsForScope: (
    canvasId: string,
    editingSessionId: string,
    epoch: number,
    acks: CanvasDraftAck[],
  ) => Promise<void>
  applyDraftAcks: (acks: CanvasDraftAck[]) => void
}

/**
 * 画布命令队列的生命周期：快照就绪后为当前画布建立队列并精确重放刷新前未确认的操作，之后以权威快照替换队列基线，更高 revision 的应用事件触发重新拉取。
 *
 * 命令冲突把远端事实标注在对应节点的草稿上，等待用户对比后决定，绝不自动重试旧内容。
 */
export function useCanvasCommandQueue({
  scope,
  queryClient,
  canvasId,
  viewSlot,
  userId,
  snapshot,
  ackDurableDraftsForScope,
  applyDraftAcks,
}: CommandQueueInput) {
  const { setState, canvasEpochRef, queueRef, queueCanvasIdRef, draftsRef, targetDraftsRef } = scope
  const { t } = useI18n()
  const pendingCommandCountRef = useRef(0)

  const reportRecoveryResult = useCallback((result: CanvasCommandRecoveryResult) => {
    const conflictMessage = result.conflicted > 0
      ? t('canvas.conflict.replayConflict')
      : result.failed > 0 ? t('canvas.conflict.replayFailed') : null
    if (result.snapshotRefreshFailure) {
      console.error('[canvas] Snapshot refresh after conflict failed:', result.snapshotRefreshFailure.cause)
    }
    setState((current) => ({
      ...current,
      conflictKind: result.failed > 0 ? 'recoverable' : result.conflicted > 0 ? 'terminal' : null,
      conflictMessage,
      snapshotRefreshFailed: Boolean(result.snapshotRefreshFailure),
    }))
  }, [setState, t])

  useEffect(() => {
    if (!snapshot) {
      return
    }
    const key = queryKeys.studio.canvas(canvasId)
    const publishSnapshot = (next: CanvasSnapshotDTO) => {
      queryClient.setQueryData<CanvasSnapshotDTO>(key, current => (
        current && compareCanvasRevisions(next.document.revision, current.document.revision) < 0
          ? undefined : next
      ))
    }
    if (queueRef.current && queueCanvasIdRef.current !== canvasId) {
      queueRef.current = null
      queueCanvasIdRef.current = null
    }
    if (queueRef.current) {
      const authoritative = queueRef.current.replaceSnapshot(snapshot)
      if (authoritative !== snapshot) {
        publishSnapshot(authoritative)
      }
      return
    }
    const capturedSessionId = getEditingSessionId()
    const capturedEpoch = canvasEpochRef.current
    const queue = new CanvasCommandQueue(canvasId, {
      initialSnapshot: snapshot,
      editingSessionId: capturedSessionId,
      viewSlot,
      userId,
      onSnapshot: publishSnapshot,
      // 该 queue 专属的 ACK：闭包捕获原用户、canvasId、视图、editingSessionId 与 epoch
      onDraftAcks: (acks) => ackDurableDraftsForScope(canvasId, capturedSessionId, capturedEpoch, acks),
    })
    queueRef.current = queue
    queueCanvasIdRef.current = canvasId
    // 刷新 / 路由切换后，按冻结顺序精确重放原 idempotencyKey 与原始命令体。
    void queue.recover()
      .then((result) => {
        if (queueRef.current !== queue) {
          return
        }
        if (result.conflicted > 0 || result.failed > 0) {
          reportRecoveryResult(result)
        }
      })
      .catch(() => {
        if (queueRef.current !== queue) {
          return
        }
        setState((current) => ({
          ...current,
          conflictKind: 'recoverable',
          conflictMessage: t('canvas.conflict.recoveryFailed'),
        }))
      })
  }, [ackDurableDraftsForScope, canvasEpochRef, canvasId, queryClient, queueCanvasIdRef, queueRef, reportRecoveryResult, setState, snapshot, t, userId, viewSlot])

  // 应用事件 WebSocket 订阅：更高 revision 直接刷新权威 Snapshot
  const refreshCanvasSnapshot = useCallback(() => {
    void queryClient.invalidateQueries({ queryKey: queryKeys.studio.canvas(canvasId) })
  }, [canvasId, queryClient])

  useCanvasVersionEvents({
    canvasId,
    enabled: Boolean(snapshot),
    revision: snapshot?.document.revision ?? '0',
    onSnapshot: refreshCanvasSnapshot,
  })

  const executeCommands = useCallback(async (commands: CanvasCommandDTO[], ack?: CanvasDraftAck[]) => {
    const queue = queueRef.current
    if (!queue) {
      throw new Error('Canvas snapshot is not ready')
    }
    pendingCommandCountRef.current += 1
    setState((current) => ({
      ...current,
      commandPending: true,
      conflictKind: null,
      conflictMessage: null,
      snapshotRefreshFailed: false,
    }))
    try {
      return await queue.enqueue(commands, ack && ack.length > 0 ? { ack } : undefined)
    } catch (error) {
      if (queueRef.current !== queue) {
        throw error
      }
      if (error instanceof CanvasCommandConflictError) {
        if (error.snapshotRefreshFailure) {
          console.error('[canvas] Snapshot refresh after conflict failed:', error.snapshotRefreshFailure.cause)
        }
        setState((current) => {
          const nextDrafts = markConflicts(current.drafts, error.conflicts)
          draftsRef.current = nextDrafts
          targetDraftsRef.current = nextDrafts
          return {
            ...current,
            drafts: nextDrafts,
            conflictKind: 'terminal',
            conflictMessage: t('canvas.conflict.serverUpdated'),
            snapshotRefreshFailed: Boolean(error.snapshotRefreshFailure),
            toast: t('canvas.toast.serverUpdated'),
          }
        })
      } else if (error instanceof CanvasQueueBlockedError) {
        setState((current) => ({
          ...current,
          conflictKind: 'recoverable',
          conflictMessage: t('canvas.conflict.queueBlocked'),
          toast: t('canvas.toast.queueBlocked'),
        }))
      } else {
        console.error('[canvas] Command batch failed:', error)
        setState((current) => ({
          ...current,
          toast: t('canvas.toast.operationFailed'),
        }))
      }
      throw error
    } finally {
      pendingCommandCountRef.current -= 1
      if (pendingCommandCountRef.current === 0) {
        setState((current) => ({ ...current, commandPending: false }))
      }
    }
  }, [draftsRef, queueRef, setState, t, targetDraftsRef])

  const retryRecovery = useCallback(async () => {
    const queue = queueRef.current
    if (!queue) {
      return undefined
    }
    try {
      const result = await queue.recover()
      if (queueRef.current !== queue) {
        return result
      }
      if (result.ackedDrafts.length > 0) {
        applyDraftAcks(result.ackedDrafts)
      }
      reportRecoveryResult(result)
      return result
    } catch (error) {
      if (queueRef.current !== queue) {
        throw error
      }
      console.error('[canvas] Queue recovery failed:', error)
      setState((current) => ({
        ...current,
        conflictKind: 'recoverable',
        conflictMessage: t('canvas.conflict.recoveryFailed'),
        toast: t('canvas.toast.recoveryFailed'),
      }))
      throw error
    }
  }, [applyDraftAcks, queueRef, reportRecoveryResult, setState, t])

  return { executeCommands, retryRecovery }
}

/** 把服务端冲突标注到对应节点或分组的草稿上，保留本地内容供用户决定。 */
function markConflicts(
  drafts: Record<string, CanvasNodeDraft>,
  conflicts: CanvasConflictDTO[],
): Record<string, CanvasNodeDraft> {
  const nextDrafts = { ...drafts }
  const mark = (id: string, conflict: NonNullable<CanvasNodeDraft['conflict']>) => {
    const existing = nextDrafts[id] ?? { generation: 0, updatedAt: Date.now() }
    nextDrafts[id] = { ...existing, conflict }
  }
  for (const conflict of conflicts) {
    switch (conflict.type) {
      case 'STALE_NODE':
      case 'NODE_RUNNING':
        mark(conflict.nodeId, { kind: conflict.type })
        break
      case 'NODE_REFERENCED':
        mark(conflict.nodeId, { kind: conflict.type, referencingNodeIds: conflict.referencingNodeIds })
        break
      case 'STALE_GROUP':
        mark(groupFlowId(conflict.groupId), { kind: conflict.type })
        break
      case 'TARGET_MISSING':
        mark(conflict.target === 'GROUP' ? groupFlowId(conflict.targetId) : conflict.targetId, { kind: conflict.type })
        break
      case 'TARGET_PRESENT':
        // 创建时 ID 已被占用，画布上没有可标注的本地草稿，只显示整体提示。
        break
      default:
        conflict satisfies never
    }
  }
  return nextDrafts
}
