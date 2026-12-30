import { useState } from 'react'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'

export function DeleteConfirmationDialog({ title, expected, description, pending, error, close, confirm }: {
  title: string
  expected: string
  description: string
  pending: boolean
  error?: string
  close: () => void
  confirm: (confirmation: string) => void
}) {
  const { t } = useI18n()
  const [value, setValue] = useState('')
  const matches = value !== '' && value === expected
  return <Dialog role="alertdialog" title={title} ariaLabel={title} pending={pending} onClose={close} className="modal-touch-target">
    <div className="modal-body chat-space-space-fields">
      <p>{description}</p>
      <label>
        <span style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>{t('chatSpace.typeToDelete', { name: expected })}</span>
        <TextInput autoComplete="off" autoCapitalize="none" spellCheck={false} readOnly={pending} value={value}
          onChange={event => setValue(event.target.value)} />
      </label>
      {error && <FieldError role="alert">{error}</FieldError>}
    </div>
    <div className="modal-footer">
      <Button variant="secondary" disabled={pending} onClick={close}>{t('shared.cancel')}</Button>
      <Button danger disabled={!matches} loading={pending} onClick={() => { if (matches && !pending) confirm(value) }}>{t('chatSpace.delete')}</Button>
    </div>
  </Dialog>
}
