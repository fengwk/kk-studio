import { useState } from 'react'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import '@/shared/ui/overlays/NameDialog.css'
import { isVersionConflict } from './chat-space-action-retry'

export function SpaceNameDialog({ initialName, save, close }: {
  initialName?: string; save: (name: string) => Promise<void>; close: () => void
}) {
  const { t } = useI18n()
  const [name, setName] = useState(initialName ?? '')
  const [pending, setPending] = useState(false)
  const [error, setError] = useState<unknown>(null)
  async function submit() {
    if (!name.trim() || pending) return
    setPending(true)
    setError(null)
    try {
      await save(name.trim())
      close()
    } catch (failure) {
      setError(failure)
    } finally {
      setPending(false)
    }
  }
  return <Dialog title={t(initialName === undefined ? 'chatSpace.newSpace' : 'chatSpace.renameSpace')}
    className="modal-touch-target" pending={pending} onClose={close}>
    <form className="modal-body ui-name-dialog" onSubmit={event => { event.preventDefault(); void submit() }}>
      <TextInput autoFocus aria-label={t('controls.name')} value={name} readOnly={pending}
        onChange={event => { setName(event.target.value); setError(null) }} />
      {Boolean(error) && <FieldError role="alert">{t(isVersionConflict(error) ? 'chatSpace.versionConflict' : 'shared.requestFailed')}</FieldError>}
      <div className="ui-name-dialog-actions">
        <Button variant="secondary" disabled={pending} onClick={close}>{t('shared.cancel')}</Button>
        <Button type="submit" loading={pending} disabled={!name.trim()}>{t('chatSpace.save')}</Button>
      </div>
    </form>
  </Dialog>
}
