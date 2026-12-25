import { useCanvasRuntime } from '@/features/canvas/CanvasRuntimeContext'
import { CanvasStage } from '@/features/canvas/CanvasStage'
import { isNotFoundError } from '@/shared/api/client'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'

export function CanvasEditor() {
  const { state, snapshot, snapshotQuery } = useCanvasRuntime()
  const { t } = useI18n()

  if (!snapshot && snapshotQuery.isError) {
    const notFound = isNotFoundError(snapshotQuery.error)
    return (
      <section className="canvas-editor-state">
        <StateBlock
          tone="danger"
          title={notFound ? t('canvas.editor.notFound') : t('canvas.editor.loadFailed')}
        />
        <p>{snapshotQuery.error.message}</p>
        <div className="canvas-editor-state-actions">
          {!notFound ? (
            <Button onClick={() => void snapshotQuery.refetch()}>{t('canvas.editor.retry')}</Button>
          ) : null}
        </div>
      </section>
    )
  }
  if (!snapshot) {
    return (
      <section className="canvas-editor-state">
        <LoadingIndicator label={t('canvas.editor.loading')} />
      </section>
    )
  }

  return (
    <section className="editor-view" tabIndex={-1} aria-label={t('canvas.editor.ariaLabel')}>
      <span className="sr-only" aria-live="polite">
        {state.commandPending || state.draftPersistPending
          ? t('canvas.editor.save.saving')
          : state.storageError ? t('canvas.editor.save.failed') : t('canvas.editor.save.saved')}
      </span>
      <CanvasStage />
    </section>
  )
}
