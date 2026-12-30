import { useState } from 'react'
import { FolderPlus } from 'lucide-react'
import { useI18n } from '@/shared/i18n'
import { NameDialog } from '@/shared/ui/overlays/NameDialog'
import { freezeTreeCreation, isChatSpaceWriteRejected, type TreeCreation } from './chat-space-action-retry'

/** Names a new directory folder. An unconfirmed write may only retry its frozen request or cancel. */
export function TreeCreationDialog({ folderId, treeVersion, onCreate, onCancel }: {
  folderId: string | null
  treeVersion: string
  onCreate: (request: TreeCreation) => Promise<void>
  onCancel: () => void
}) {
  const { t } = useI18n()
  const [frozen, setFrozen] = useState<TreeCreation>()

  async function submit(name: string) {
    const request = frozen ?? freezeTreeCreation(name, folderId, treeVersion)
    try {
      await onCreate(request)
    } catch (failure) {
      if (isChatSpaceWriteRejected(failure, Boolean(frozen))) {
        setFrozen(undefined)
        throw failure
      }
      setFrozen(request)
      throw new Error(t('chatSpace.createOutcomeUnknown'), { cause: failure })
    }
  }

  return <NameDialog
    title={t('chatSpace.newFolder')}
    headerIcon={<FolderPlus aria-hidden="true" />}
    retryOnly={Boolean(frozen)}
    confirmLabel={t(frozen ? 'chatSpace.retryCreation' : 'chatSpace.createFolder')}
    onConfirm={submit}
    onCancel={onCancel}
  />
}
