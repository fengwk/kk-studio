import { useId, useRef, useState, type ReactNode } from 'react'
import { Switch } from '@/shared/ui/controls/Switch'
import { NumberInput } from '@/shared/ui/controls/NumberInput'
import { Select } from '@/shared/ui/controls/Select'
import { TagInput } from '@/shared/ui/controls/TagInput'
import { TagInputField } from '@/shared/ui/controls/TagInputField'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { HelpHint } from '@/shared/ui/controls/HelpHint'
import { useI18n } from '@/shared/i18n'

export function SettingsCard({
  title,
  description,
  children,
}: {
  title: string
  description?: string
  children: ReactNode
}) {
  const titleId = useId()
  return (
    <section className="settings-card" aria-labelledby={titleId}>
      <header className="settings-card-header">
        <h2 id={titleId}>{title}</h2>
        {description ? <p>{description}</p> : null}
      </header>
      {children}
    </section>
  )
}

export function SettingsSwitchRow({
  label,
  description,
  checked,
  onChange,
  disabled = false,
  fieldPath,
  nullable = false,
}: {
  label: string
  description?: string
  checked: boolean
  onChange: (next: boolean) => void
  disabled?: boolean
  fieldPath?: string
  nullable?: boolean
}) {
  const { t } = useI18n()
  return (
    <div
      className="settings-row"
      data-settings-field-path={fieldPath}
      data-settings-nullable={nullable}
    >
      <div className="settings-row-text">
        <strong>{label}</strong>
        {description ? <HelpHint label={t('shared.helpAbout', { topic: label })}>{description}</HelpHint> : null}
      </div>
      <Switch checked={checked} onChange={onChange} label={label} disabled={disabled} />
    </div>
  )
}

export function SettingsTextField({
  label,
  value,
  onChange,
  placeholder,
  disabled = false,
  type = 'text',
  description,
  hint,
  maxLength,
  fieldPath,
  nullable = false,
  error,
}: {
  label: string
  value: string
  onChange: (next: string) => void
  placeholder?: string
  disabled?: boolean
  type?: 'text' | 'password'
  description?: string
  hint?: string
  maxLength?: number
  fieldPath?: string
  nullable?: boolean
  error?: string
}) {
  const fieldId = useId()
  const text = description ?? hint
  const errorId = `${fieldId}-error`
  return (
    <div
      className="settings-field"
      data-settings-field-path={fieldPath}
      data-settings-nullable={nullable}
    >
      <FieldLabel htmlFor={fieldId} help={text}>{label}</FieldLabel>
      <TextInput
        id={fieldId}
        className="settings-input"
        type={type}
        value={value}
        placeholder={placeholder}
        maxLength={maxLength}
        disabled={disabled}
        invalid={Boolean(error)}
        aria-describedby={error ? errorId : undefined}
        onChange={(event) => onChange(event.target.value)}
      />
      {error ? (
        <span id={errorId} className="settings-field-error" role="alert">
          {error}
        </span>
      ) : null}
    </div>
  )
}

/**
 * 数值输入：draft 中一切数值字段（Long 与 Integer）都保持字符串，输入框直接读写该字符串，
 * 只剥离非数字字符（非有损），避免受控 number input 的失焦/清空竞态。
 */
export function SettingsNumberField({
  label,
  value,
  onChange,
  min,
  max,
  step = 1,
  disabled = false,
  description,
  hint,
  fieldPath,
  nullable = false,
  error,
}: {
  label: string
  value: string
  onChange: (next: string) => void
  min?: number
  max?: number
  step?: number
  disabled?: boolean
  description?: string
  hint?: string
  fieldPath?: string
  nullable?: boolean
  error?: string
}) {
  const fieldId = useId()
  const text = description ?? hint
  const errorId = `${fieldId}-error`
  return (
    <div
      className="settings-field"
      data-settings-field-path={fieldPath}
      data-settings-nullable={nullable}
      data-settings-min={min}
      data-settings-max={max}
    >
      <FieldLabel htmlFor={fieldId} help={text}>{label}</FieldLabel>
      <NumberInput
        id={fieldId}
        value={value}
        min={min}
        max={max}
        step={step}
        disabled={disabled}
        invalid={error != null}
        aria-describedby={error ? errorId : undefined}
        onChange={onChange}
      />
      {error ? (
        <span id={errorId} className="settings-field-error" role="alert">
          {error}
        </span>
      ) : null}
    </div>
  )
}

export interface SettingsSelectOption {
  value: string
  label: string
}

export function SettingsSelectField({
  label,
  value,
  options,
  onChange,
  disabled = false,
  placeholder,
  description,
  hint,
  fieldPath,
  nullable = false,
}: {
  label: string
  value: string
  options: SettingsSelectOption[]
  onChange: (next: string) => void
  disabled?: boolean
  placeholder?: string
  description?: string
  hint?: string
  fieldPath?: string
  nullable?: boolean
}) {
  const fieldId = useId()
  const text = description ?? hint
  return (
    <div
      className="settings-field"
      data-settings-field-path={fieldPath}
      data-settings-nullable={nullable}
      data-settings-options={options.map((option) => option.value).join(',')}
    >
      <FieldLabel htmlFor={fieldId} help={text}>{label}</FieldLabel>
      <Select
        id={fieldId}
        value={value}
        options={options}
        disabled={disabled}
        placeholder={placeholder}
        onChange={onChange}
      />
    </div>
  )
}

export function SettingsTextListField({
  label,
  value,
  onChange,
  max,
  disabled = false,
  hint,
  fieldPath,
  nullable = false,
  error,
}: {
  label: string
  value: string[]
  onChange: (next: string[]) => void
  max?: number
  disabled?: boolean
  hint?: string
  fieldPath?: string
  nullable?: boolean
  error?: string
}) {
  const fieldId = useId()
  const inputRef = useRef<HTMLInputElement>(null)
  const [pending, setPending] = useState('')
  const errorId = `${fieldId}-error`
  // Keep pending text in the draft so saving directly from the input includes it.
  const committed = pending.trim() === '' ? value : value.slice(0, -1)
  const commit = () => setPending('')
  const updatePending = (raw: string) => {
    const entry = raw.trim()
    setPending(raw)
    onChange(entry === '' ? committed : [...committed, entry])
  }

  return (
    <div
      className="settings-field"
      data-settings-field-path={fieldPath}
      data-settings-nullable={nullable}
      data-settings-max={max}
    >
      <FieldLabel htmlFor={fieldId} help={hint}>{label}</FieldLabel>
      <TagInputField
        containerClassName={['ui-tag-input', disabled && 'is-disabled'].filter(Boolean).join(' ')}
        committed={committed}
        inputValue={pending}
        isInvalid={Boolean(error)}
        disabled={disabled}
        inputDisabled={disabled || (max != null && committed.length >= max)}
        inputId={fieldId}
        inputRef={inputRef}
        ariaLabel={label}
        localError={null}
        describedBy={error ? errorId : undefined}
        onContainerClick={() => inputRef.current?.focus()}
        onInputChange={updatePending}
        onKeyDown={(event) => {
          if (event.nativeEvent.isComposing || event.key === 'Process') {
            return
          }
          if (event.key === 'Enter' || event.key === ',') {
            event.preventDefault()
            commit()
          }
        }}
        onBlur={commit}
        onRemove={(index) => onChange(value.filter((_, position) => position !== index))}
      />
      {error ? (
        <span id={errorId} className="settings-field-error" role="alert">
          {error}
        </span>
      ) : null}
    </div>
  )
}

export function SettingsIntegerListField({
  label,
  value,
  onChange,
  min = 400,
  max = 599,
  disabled = false,
  description,
  hint,
  placeholder,
  fieldPath,
  nullable = false,
}: {
  label: string
  value: (number | string)[]
  onChange: (next: (number | string)[]) => void
  min?: number
  max?: number
  disabled?: boolean
  description?: string
  hint?: string
  placeholder?: string
  fieldPath?: string
  nullable?: boolean
}) {
  const fieldId = useId()
  const text = description ?? hint

  return (
    <div
      className="settings-field"
      data-settings-field-path={fieldPath}
      data-settings-nullable={nullable}
      data-settings-min={min}
      data-settings-max={max}
    >
      <FieldLabel htmlFor={fieldId} help={text}>{label}</FieldLabel>
      <TagInput
        id={fieldId}
        value={value}
        onChange={onChange}
        min={min}
        max={max}
        placeholder={placeholder}
        disabled={disabled}
        ariaLabel={label}
      />
    </div>
  )
}
