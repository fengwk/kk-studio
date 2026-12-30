import { ChevronDown, ChevronUp, X } from 'lucide-react'
import { FieldError } from './FieldError'
import { useI18n } from '@/shared/i18n'
import { useLayoutEffect, useRef, type RefObject } from 'react'

interface TagInputFieldProps {
  containerClassName: string
  committed: (number | string)[]
  invalidItems?: boolean[]
  inputValue: string
  isInvalid: boolean
  disabled: boolean
  inputDisabled?: boolean
  inputId: string
  inputRef: RefObject<HTMLInputElement | null>
  placeholder?: string
  ariaLabel?: string
  localError: string | null
  onContainerClick: () => void
  onInputChange: (nextText: string, event?: InputEvent) => void
  onKeyDown: (event: React.KeyboardEvent<HTMLInputElement>) => void
  onBlur: () => void
  onFocus?: () => void
  onPaste?: (event: React.ClipboardEvent<HTMLInputElement>) => void
  describedBy?: string
  onRemove: (index: number) => void
  onMove?: (from: number, to: number) => void
  inputRole?: 'combobox'
  inputAriaControls?: string
  inputAriaExpanded?: boolean
  inputAriaActivedescendant?: string
  inputAriaAutocomplete?: 'list'
}

/**
 * TagInput 的呈现：已提交标签、移除按钮、单行输入与本地校验提示。
 *
 * <p>点击容器空白处把焦点交给输入框；disabled 隐藏移除按钮，inputDisabled 只禁用输入框。
 */
export function TagInputField({
  containerClassName,
  committed,
  invalidItems,
  inputValue,
  isInvalid,
  disabled,
  inputDisabled,
  inputId,
  inputRef,
  placeholder,
  ariaLabel,
  localError,
  onContainerClick,
  onInputChange,
  onKeyDown,
  onBlur,
  onFocus,
  onPaste,
  describedBy,
  onRemove,
  onMove,
  inputRole,
  inputAriaControls,
  inputAriaExpanded,
  inputAriaActivedescendant,
  inputAriaAutocomplete,
}: TagInputFieldProps) {
  const { t } = useI18n()
  const movedButton = useRef<HTMLButtonElement | null>(null)
  useLayoutEffect(() => {
    const button = movedButton.current
    movedButton.current = null
    if (!button) return
    // 移至首尾后原方向禁用，焦点转给同一标签的反向按钮。
    const target = button.disabled
      ? button.parentElement?.querySelector<HTMLButtonElement>('.ui-tag-move:enabled')
      : button
    target?.focus()
  }, [committed])
  return (
    <div className="ui-tag-input-container">
      <div
        className={containerClassName}
        data-ui-focus="within"
        data-invalid={isInvalid || undefined}
        onClick={onContainerClick}
      >
        {committed.map((item, index) => (
          <span
            key={onMove ? item : `${item}-${index}`}
            className={['ui-tag-item', invalidItems?.[index] && 'is-invalid'].filter(Boolean).join(' ')}
          >
            <span>{String(item)}</span>
            {!disabled && onMove && (
              <>
                <button
                  type="button"
                  className="ui-tag-move"
                  aria-label={t('controls.tagInput.moveUp', { item: String(item) })}
                  disabled={index === 0}
                  onClick={(event) => {
                    event.stopPropagation()
                    movedButton.current = event.currentTarget
                    onMove(index, index - 1)
                  }}
                >
                  <ChevronUp size={12} aria-hidden="true" />
                </button>
                <button
                  type="button"
                  className="ui-tag-move"
                  aria-label={t('controls.tagInput.moveDown', { item: String(item) })}
                  disabled={index === committed.length - 1}
                  onClick={(event) => {
                    event.stopPropagation()
                    movedButton.current = event.currentTarget
                    onMove(index, index + 1)
                  }}
                >
                  <ChevronDown size={12} aria-hidden="true" />
                </button>
              </>
            )}
            {!disabled && (
              <button
                type="button"
                className="ui-tag-remove"
                aria-label={t('controls.tagInput.remove', { item: String(item) })}
                onClick={(event) => {
                  event.stopPropagation()
                  onRemove(index)
                }}
              >
                <X size={12} aria-hidden="true" />
              </button>
            )}
          </span>
        ))}

        <input
          ref={inputRef}
          id={inputId}
          type="text"
          className="ui-tag-input-field"
          data-ui-focus="delegate"
          value={inputValue}
          role={inputRole}
          aria-autocomplete={inputAriaAutocomplete}
          aria-expanded={inputAriaExpanded}
          aria-controls={inputAriaControls}
          aria-activedescendant={inputAriaActivedescendant}
          onChange={(event) => onInputChange(event.target.value, event.nativeEvent instanceof InputEvent ? event.nativeEvent : undefined)}
          onKeyDown={onKeyDown}
          onFocus={onFocus}
          onBlur={onBlur}
          onPaste={onPaste}
          placeholder={committed.length === 0 ? placeholder : undefined}
          disabled={inputDisabled ?? disabled}
          aria-label={ariaLabel}
          aria-invalid={isInvalid}
          aria-describedby={
            [describedBy, localError ? `${inputId}-error` : undefined].filter(Boolean).join(' ') || undefined
          }
        />
      </div>

      {localError ? (
        <FieldError id={`${inputId}-error`} role="alert">{localError}</FieldError>
      ) : null}
    </div>
  )
}
