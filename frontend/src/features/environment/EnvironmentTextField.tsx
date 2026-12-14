import { useId } from 'react'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { TextInput, type TextInputProps } from '@/shared/ui/controls/TextInput'

export function EnvironmentTextField({ label, help, error, ...props }: Omit<TextInputProps, 'id' | 'invalid'> & {
  label: string
  help?: string
  error?: string
}) {
  const id = useId()
  const errorId = `${id}-error`
  return <div className="form-group">
    <FieldLabel htmlFor={id} help={help} required={props.required}>{label}</FieldLabel>
    <TextInput {...props} id={id} invalid={!!error} aria-describedby={error ? errorId : undefined} />
    {error && <FieldError id={errorId} role="alert">{error}</FieldError>}
  </div>
}
