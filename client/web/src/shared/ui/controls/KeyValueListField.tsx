import { X } from 'lucide-react'
import { useId } from 'react'
import { Button } from './Button'
import { FieldError } from './FieldError'
import { FieldLabel } from './FieldLabel'
import { IconButton } from './IconButton'
import { TextInput, type TextInputProps } from './TextInput'
import './KeyValueListField.css'

type RowInput = Pick<TextInputProps, 'placeholder' | 'required' | 'readOnly' | 'invalid' | 'type' | 'autoComplete'> & {
  'aria-label': string
  value: string
  onChange: NonNullable<TextInputProps['onChange']>
}

interface KeyValueRow {
  id: number
  keyInput: RowInput
  valueInput: RowInput
  removeLabel: string
  onRemove: () => void
  errorMessage?: string
}

export function KeyValueListField({ label, rows, addLabel, onAdd }: {
  label: string
  rows: KeyValueRow[]
  addLabel: string
  onAdd: () => void
}) {
  const id = useId()
  return <div className="form-group ui-key-value-list">
    <FieldLabel>{label}</FieldLabel>
    {rows.map(({ id: rowId, keyInput, valueInput, removeLabel, onRemove, errorMessage }) => {
      const errorId = `${id}-${rowId}-error`
      return <div className="ui-key-value-row" key={rowId}>
        <TextInput {...keyInput} aria-describedby={keyInput.invalid && errorMessage ? errorId : undefined} />
        <TextInput {...valueInput} aria-describedby={valueInput.invalid && errorMessage ? errorId : undefined} />
        <IconButton label={removeLabel} onClick={onRemove}><X size={16} /></IconButton>
        {errorMessage && <div className="ui-key-value-error"><FieldError id={errorId} role="alert">{errorMessage}</FieldError></div>}
      </div>
    })}
    <Button variant="secondary" size="compact" onClick={onAdd}>{addLabel}</Button>
  </div>
}
