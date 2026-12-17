import { useState } from 'react'
import { FolderPlus, Palette } from 'lucide-react'
import { useI18n } from '@/shared/i18n'
import { NameDialog } from '@/shared/ui/overlays/NameDialog'
import { freezeTreeCreation, isCreateRejected, type TreeCreation } from './chat-space-action-retry'

const KINDS = {
  folder: { title: 'chatSpace.newFolder', confirm: 'chatSpace.createFolder', Icon: FolderPlus },
  canvas: { title: 'chatSpace.newCanvas', confirm: 'chatSpace.createCanvas', Icon: Palette },
} as const

/** Names a new directory folder or Canvas. An unconfirmed write may only retry its frozen request or cancel. */
export function TreeCreationDialog({ kind, folderId, treeVersion, onCreate, onCancel }: {
  kind: keyof typeof KINDS
  folderId: string | null
  treeVersion: string
  onCreate: (request: TreeCreation<string | null>) => Promise<void>
  onCancel: () => void
}) {
  const { t } = useI18n()
  const [frozen, setFrozen] = useState<TreeCreation<string | null>>()
  const { title, confirm, Icon } = KINDS[kind]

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
    title={t(title)}
    headerIcon={<Icon aria-hidden="true" />}
    retryOnly={Boolean(frozen)}
    confirmLabel={t(frozen ? 'chatSpace.retryCreation' : confirm)}
    onConfirm={submit}
    onCancel={onCancel}
  />
}
