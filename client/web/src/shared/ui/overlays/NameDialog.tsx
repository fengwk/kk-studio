import { useEffect, useId, useRef, useState, type FormEvent, type ReactNode } from 'react'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from './Dialog'

interface NameDialogProps {
  title: string
  headerIcon?: ReactNode
  initialName?: string
  confirmLabel?: string
  /** An uncertain write can be retried or explicitly cancelled, but not edited. */
  retryOnly?: boolean
  onConfirm: (name: string) => void | Promise<void>
  onCancel: () => void
  validate?: (name: string) => string | undefined
}

/** Shared naming interaction. Domain identity, persistence and retry requests stay with the caller. */
export function NameDialog({
  title, headerIcon, initialName = '', confirmLabel, retryOnly = false, onConfirm, onCancel, validate,
}: NameDialogProps) {
  const { t } = useI18n()
  const nameId = useId()
  const errorId = nameId + '-error'
  const inputRef = useRef<HTMLInputElement>(null)
  const [name, setName] = useState(initialName)
  const [error, setError] = useState<{ text: string; field: boolean }>()
  const [pending, setPending] = useState(false)

  useEffect(() => {
    const input = inputRef.current
    if (input && input.value) input.select()
  }, [])

  async function submit(event: FormEvent) {
    event.preventDefault()
    if (pending) return
    const value = name.trim()
    const message = value ? validate?.(value) : t('controls.nameRequired')
    if (message) {
      setError({ text: message, field: true })
      return
    }
    setPending(true)
    setError(undefined)
    try {
      await onConfirm(value)
    } catch (failure) {
      setError({ text: failure instanceof Error ? failure.message : t('shared.requestFailed'), field: false })
    } finally {
      setPending(false)
    }
  }

  return <Dialog title={title} headerIcon={headerIcon} className="modal-touch-target" onClose={onCancel} pending={pending || retryOnly}>
    <form noValidate className="modal-card-form" onSubmit={event => void submit(event)}>
      <div className="modal-body">
        <div className="form-group">
          <FieldLabel htmlFor={nameId} required>{t('controls.name')}</FieldLabel>
          <TextInput ref={inputRef} id={nameId} autoFocus required readOnly={pending || retryOnly} value={name}
            invalid={error?.field} aria-describedby={error ? errorId : undefined}
            onKeyDown={event => {
              if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) {
                event.preventDefault()
              }
            }}
            onChange={event => { setName(event.target.value); setError(undefined) }} />
          {error && <FieldError id={errorId} role="alert">{error.text}</FieldError>}
        </div>
      </div>
      <div className="modal-footer">
        <Button variant="secondary" onClick={onCancel} disabled={pending}>{t('shared.cancel')}</Button>
        <Button type="submit" loading={pending}>{confirmLabel ?? t('shared.confirm')}</Button>
      </div>
    </form>
  </Dialog>
}
