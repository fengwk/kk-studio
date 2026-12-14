import { useEffect, useRef, useState } from 'react'
import { TagInputField } from './TagInputField'
import './TagInput.css'

export interface StringTagInputProps {
  id: string
  label: string
  value: string[]
  onChange: (next: string[]) => void
  placeholder?: string
  invalid?: boolean
  disabled?: boolean
  max?: number
  describedBy?: string
  validateEntry?: (entry: string, previous: readonly string[]) => string | undefined
  error?: string
}

function sameItems(left: readonly string[], right: readonly string[]): boolean {
  return left.length === right.length && left.every((item, index) => item === right[index])
}

/** 字符串标签输入：输入内容随编辑即时写回，回车或逗号结束编辑。 */
export function StringTagInput({
  id,
  label,
  value,
  onChange,
  placeholder,
  invalid = false,
  disabled = false,
  max,
  describedBy,
  validateEntry,
  error,
}: StringTagInputProps) {
  const inputRef = useRef<HTMLInputElement>(null)
  const [pending, setPending] = useState('')
  const [rejected, setRejected] = useState(false)
  const prevValueRef = useRef(value)
  const lastEmittedRef = useRef<string[] | null>(null)

  const externallyChanged = value !== prevValueRef.current
    && !(lastEmittedRef.current != null && sameItems(value, lastEmittedRef.current))
  useEffect(() => {
    prevValueRef.current = value
    if (externallyChanged) {
      lastEmittedRef.current = null
      setPending('')
      setRejected(false)
    }
  }, [externallyChanged, value])

  const activePending = externallyChanged ? '' : pending
  const activeRejected = externallyChanged ? false : rejected

  // Pending is also present as the last value so form codecs can validate it on submit.
  const pendingEntry = activePending.trim()
  const hasPendingInValue = pendingEntry !== '' && value.at(-1) === pendingEntry
  const committed = hasPendingInValue ? value.slice(0, -1) : value
  const pendingError = pendingEntry && (activeRejected || error) ? validateEntry?.(pendingEntry, committed) : undefined
  const itemErrors = validateEntry
    ? committed.map((entry, index) => validateEntry(entry, committed.slice(0, index)))
    : undefined
  const localError = pendingError ?? itemErrors?.find(Boolean) ?? error ?? null

  const emit = (next: string[]) => {
    lastEmittedRef.current = next
    onChange(next)
  }

  const updatePending = (raw: string) => {
    const entry = raw.trim()
    setPending(raw)
    setRejected(false)
    emit(entry === '' ? committed : [...committed, entry])
  }
  const commit = (raw = activePending) => {
    const entry = raw.trim()
    if (entry === '') {
      setPending('')
      setRejected(false)
      return
    }
    if (validateEntry?.(entry, committed)) {
      setRejected(true)
      return
    }
    setPending('')
    setRejected(false)
  }
  const commitPastedList = (raw: string) => {
    const parts = raw.split(',').map((part) => part.trim()).filter(Boolean)
    const nextCommitted = [...committed]
    let firstRejected: string | null = null
    for (const part of parts) {
      if (max != null && nextCommitted.length >= max) {
        break
      }
      if (validateEntry?.(part, nextCommitted)) {
        if (firstRejected === null) {
          firstRejected = part
        }
        continue
      }
      nextCommitted.push(part)
    }
    if (firstRejected !== null && (max == null || nextCommitted.length < max)) {
      setPending(firstRejected)
      setRejected(true)
      emit([...nextCommitted, firstRejected])
      return
    }
    setPending('')
    setRejected(false)
    emit(nextCommitted)
  }

  return (
    <TagInputField
      containerClassName={['ui-tag-input', disabled && 'is-disabled'].filter(Boolean).join(' ')}
      committed={committed}
      invalidItems={itemErrors?.map(Boolean)}
      inputValue={activePending}
      isInvalid={Boolean(invalid || localError)}
      disabled={disabled}
      inputDisabled={disabled || (max != null && committed.length >= max)}
      inputId={id}
      inputRef={inputRef}
      ariaLabel={label}
      placeholder={placeholder}
      localError={localError}
      describedBy={describedBy}
      onContainerClick={() => inputRef.current?.focus()}
      onInputChange={(raw, event) => {
        if (event?.inputType === 'insertFromPaste' && !event.isComposing && raw.includes(',')) {
          commitPastedList(raw)
          return
        }
        updatePending(raw)
        if (validateEntry && event?.inputType === 'insertFromPaste' && !event.isComposing) commit(raw)
      }}
      onKeyDown={(event) => {
        if (event.nativeEvent.isComposing || event.key === 'Process') {
          return
        }
        if (event.key === 'Enter' || event.key === ',') {
          event.preventDefault()
          commit()
        }
      }}
      onBlur={() => commit()}
      onRemove={(index) => {
        const next = committed.filter((_, position) => position !== index)
        emit(pendingEntry ? [...next, pendingEntry] : next)
      }}
    />
  )
}
