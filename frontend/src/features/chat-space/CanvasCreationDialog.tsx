import { useState } from 'react'
import { Palette } from 'lucide-react'
import { useI18n } from '@/shared/i18n'
import { NameDialog } from '@/shared/ui/overlays/NameDialog'
import { freezeTreeCreation, isCreateRejected, type TreeCreation } from './chat-space-action-retry'

export function CanvasCreationDialog({ folderId, treeVersion, onCreate, onCancel }: {
  folderId: string | null
  treeVersion: string
  onCreate: (request: TreeCreation<string | null>) => Promise<void>
  onCancel: () => void
}) {
  const { t } = useI18n()
  const [frozen, setFrozen] = useState<TreeCreation<string | null>>()

  async function submit(name: string) {
    const request = frozen ?? freezeTreeCreation(name, folderId, treeVersion)
    try {
      await onCreate(request)
    } catch (failure) {
      if (isCreateRejected(failure)) {
        setFrozen(undefined)
        throw failure
      }
      setFrozen(request)
      throw new Error(t('chatSpace.createOutcomeUnknown'), { cause: failure })
    }
  }

  return <NameDialog
    title={t('chatSpace.newCanvas')}
    headerIcon={<Palette aria-hidden="true" />}
    retryOnly={Boolean(frozen)}
    confirmLabel={t(frozen ? 'chatSpace.retryCreation' : 'chatSpace.createCanvas')}
    onConfirm={submit}
    onCancel={onCancel}
  />
}
