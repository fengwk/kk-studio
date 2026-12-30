import { useState } from 'react'
import { FolderPlus } from 'lucide-react'
import { useI18n } from '@/shared/i18n'
import { NameDialog } from '@/shared/ui/overlays/NameDialog'
import { freezeTreeCreation, isSpaceWriteRejected, type TreeCreation } from './space-action-retry'

/** Names a new directory folder. An unconfirmed write may only retry its frozen request or cancel. */
export function TreeCreationDialog({ folderId, onCreate, onCancel }: {
  folderId: string | null
  onCreate: (request: TreeCreation) => Promise<void>
  onCancel: () => void
}) {
  const { t } = useI18n()
  const [frozen, setFrozen] = useState<TreeCreation>()

  async function submit(name: string) {
    const request = frozen ?? freezeTreeCreation(name, folderId)
    try {
      await onCreate(request)
    } catch (failure) {
      if (isSpaceWriteRejected(failure, Boolean(frozen))) {
        setFrozen(undefined)
        throw failure
      }
      setFrozen(request)
      throw new Error(t('space.createOutcomeUnknown'), { cause: failure })
    }
  }

  return <NameDialog
    title={t('space.newFolder')}
    headerIcon={<FolderPlus aria-hidden="true" />}
    retryOnly={Boolean(frozen)}
    confirmLabel={t(frozen ? 'space.retryCreation' : 'space.createFolder')}
    onConfirm={submit}
    onCancel={onCancel}
  />
}
