import { useCanvasRuntime } from '@/features/canvas/CanvasRuntimeContext'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'

/** 在依赖函数目录的操作旁反馈目录状态。 */
export function CanvasFunctionCatalogNotice({ showMissing = false }: { showMissing?: boolean }) {
  const { modelsQuery } = useCanvasRuntime()
  const { t } = useI18n()
  if (modelsQuery.isPending) {
    return <LoadingIndicator size="sm" className="canvas-catalog-loading" label={t('canvas.catalog.loading')} />
  }
  if (modelsQuery.isError) {
    return (
      <div className="canvas-catalog-error">
        <span role="alert">{t('canvas.catalog.failed')}</span>
        <Button variant="secondary" loading={modelsQuery.isFetching} onClick={() => void modelsQuery.refetch()}>
          {t('canvas.editor.retry')}
        </Button>
      </div>
    )
  }
  return showMissing ? <p role="status">{t('canvas.catalog.functionMissing')}</p> : null
}
