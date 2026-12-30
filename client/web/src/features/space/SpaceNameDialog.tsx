import { MessagesSquare } from 'lucide-react'
import { useI18n } from '@/shared/i18n'
import { NameDialog } from '@/shared/ui/overlays/NameDialog'
import { isVersionConflict } from './space-action-retry'

export function SpaceNameDialog({ initialName, save, close }: {
  initialName?: string
  save: (name: string) => Promise<void>
  close: () => void
}) {
  const { t } = useI18n()
  return <NameDialog
    title={t(initialName === undefined ? 'space.newSpace' : 'space.renameSpace')}
    headerIcon={<MessagesSquare aria-hidden="true" />}
    initialName={initialName}
    confirmLabel={t('space.save')}
    onCancel={close}
    onConfirm={async name => {
      try {
        await save(name)
      } catch (failure) {
        throw new Error(t(isVersionConflict(failure) ? 'space.versionConflict' : 'shared.requestFailed'), { cause: failure })
      }
      close()
    }}
  />
}
