import { isNodeDirty, type CanvasNodeDraft } from '@/features/canvas/canvas-drafts'
import { useCanvasRuntime } from '@/features/canvas/CanvasRuntimeContext'
import { groupIdFromFlowId } from '@/features/canvas/projection'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'

type Translate = (key: TranslationKey, values?: Record<string, string | number>) => string

/** 草稿冲突的用户文案只由冲突种类决定，节点名在这里插值。 */
function draftConflictMessage(
  draftId: string,
  draft: CanvasNodeDraft,
  conflict: NonNullable<CanvasNodeDraft['conflict']>,
  nodeNames: ReadonlyMap<string, string>,
  t: Translate,
): string {
  switch (conflict.kind) {
    case 'TARGET_MISSING':
      if (groupIdFromFlowId(draftId)) {
        return t('canvas.conflict.groupDeleted')
      }
      if (!isNodeDirty(draft)) {
        return t('canvas.conflict.nodeDeleted')
      }
      return draft.text?.name
        ? t('canvas.conflict.remoteDeletedNamed', { name: draft.text.name })
        : t('canvas.conflict.remoteDeleted')
    case 'NODE_REFERENCED':
      return t('canvas.conflict.nodeReferenced', {
        names: (conflict.referencingNodeIds ?? []).flatMap((id) => nodeNames.get(id) ?? []).join(', '),
      })
    case 'NODE_RUNNING':
      return t('canvas.conflict.nodeRunning', { name: nodeNames.get(draftId) ?? '' })
    case 'STALE_GROUP':
      return t('canvas.conflict.staleGroup')
    case 'STALE_NODE':
    case 'TARGET_PRESENT':
      return t('canvas.conflict.staleNode')
  }
}

export function CanvasOverlays() {
  const {
    state,
    snapshot,
    snapshotQuery,
    dismissDraft,
    retryDraft,
    retryDraftPersist,
    retryRecovery,
    dismissConflictMessage,
    saveDraftAsNewNode,
  } = useCanvasRuntime()
  const { t } = useI18n()
  const uploads = Object.entries(state.uploadProgress)

  const conflictedEntries = Object.entries(state.drafts).flatMap(([draftId, draft]) => (
    draft.conflict ? [{ draftId, draft, conflict: draft.conflict }] : []
  ))
  const nodeNames = new Map(snapshot?.nodes.map((node) => [node.id, node.name]))

  const canRetryRecovery = Boolean(state.conflictMessage) && state.conflictKind === 'recoverable'
  const conflictMessage = conflictedEntries.length === 0 || canRetryRecovery ? state.conflictMessage : null

  return (
    <>
      <div className="canvas-notices">
        <div className={`toast ${state.toast ? 'visible' : ''}`} id="toast" role="status" aria-live="polite">
          {state.toast}
        </div>
        {state.storageError ? (
          <div className="canvas-storage-error-banner" role="alert">
            <span>{state.storageError}</span>
            <Button size="compact" onClick={() => void retryDraftPersist()}>
              {t('shared.retry')}
            </Button>
          </div>
        ) : null}
        {conflictedEntries.map(({ draftId, draft, conflict }) => {
          const canRetry = conflict.kind !== 'TARGET_MISSING' && isNodeDirty(draft)
          const canSaveAsNew = isNodeDirty(draft, 'text') || isNodeDirty(draft, 'function')
          return (
            <div key={draftId} className="canvas-conflict-banner" role="alert" data-node-id={draftId}>
              <span className="canvas-conflict-message">
                {draftConflictMessage(draftId, draft, conflict, nodeNames, t)}
              </span>
              <div className="canvas-conflict-actions">
                {canRetry ? (
                  <Button variant="secondary" size="compact" onClick={() => void retryDraft(draftId)}>
                    {t('canvas.conflict.retryLatest')}
                  </Button>
                ) : null}
                {canSaveAsNew ? (
                  <Button variant="secondary" size="compact" onClick={() => void saveDraftAsNewNode(draftId)}>
                    {t('canvas.conflict.saveAsNew')}
                  </Button>
                ) : null}
                <Button
                  variant="secondary"
                  size="compact"
                  danger={isNodeDirty(draft)}
                  onClick={() => dismissDraft(draftId)}
                >
                  {t(isNodeDirty(draft) ? 'canvas.conflict.discard' : 'shared.close')}
                </Button>
              </div>
            </div>
          )
        })}
        {snapshotQuery.isRefetchError ? (
          <div className="canvas-conflict-banner" role="alert">
            <span className="canvas-conflict-message">{t('canvas.editor.refreshFailed')}</span>
            <div className="canvas-conflict-actions">
              <Button
                variant="secondary"
                size="compact"
                loading={snapshotQuery.isFetching}
                onClick={() => void snapshotQuery.refetch()}
              >
                {t('shared.retry')}
              </Button>
            </div>
          </div>
        ) : null}
        {conflictMessage ? (
          <div className="canvas-conflict-banner" role="alert">
            <span className="canvas-conflict-message">{conflictMessage}</span>
            <div className="canvas-conflict-actions">
              {canRetryRecovery ? (
                <Button
                  variant="secondary"
                  size="compact"
                  onClick={() => void retryRecovery().catch(() => undefined)}
                >
                  {t('shared.retry')}
                </Button>
              ) : null}
              <Button variant="secondary" size="compact" onClick={dismissConflictMessage}>
                {t('shared.close')}
              </Button>
            </div>
          </div>
        ) : null}
      </div>
      {uploads.length > 0 ? (
        <div className="canvas-upload-progress" role="status" aria-live="polite">
          {uploads.map(([name, progress]) => (
            <span key={name}>
              {name.split(':')[0]}
              {' '}
              {Math.round(progress * 100)}
              %
            </span>
          ))}
        </div>
      ) : null}
    </>
  )
}
