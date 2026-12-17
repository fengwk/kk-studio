import { lazy, Suspense } from 'react'
import { useOptionalCatalogRuntime } from '@/features/catalog/CatalogRuntimeContext'
import { useI18n } from '@/shared/i18n'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { DialogLoading } from '@/shared/ui/overlays/DialogLoading'

const ResourceEditorModal = lazy(async () => {
  const module = await import('@/features/catalog/AiConsoleResourceEditorModal')
  return { default: module.ResourceEditorModal }
})

export function ResourceEditorDialog() {
  const { t } = useI18n()
  const controller = useOptionalCatalogRuntime()
  if (!controller?.resourceEditorModal.modal) {
    return null
  }
  return (
    <Suspense fallback={<DialogLoading label={t('ai.common.loadingResourceEditor')} />}>
      <ResourceEditorModal {...controller.resourceEditorModal} />
    </Suspense>
  )
}

export function ResourceDeleteDialog() {
  const controller = useOptionalCatalogRuntime()
  if (!controller?.resourceDeleteConfirmModal.modal) {
    return null
  }
  return (
    <ConfirmActionModal {...controller.resourceDeleteConfirmModal} className="modal-touch-target" />
  )
}
