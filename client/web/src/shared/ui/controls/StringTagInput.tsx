import { useEffect, useRef, useState } from 'react'
import { TagInputField } from './TagInputField'
import './TagInput.css'

export interface TagCandidate {
  name: string
  description?: string | null
}

export interface TagCandidateStatus {
  loading?: boolean
  attempted?: boolean
  failed?: number
  total?: number
}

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
  candidates?: readonly TagCandidate[]
  candidateStatus?: TagCandidateStatus
  onCandidatesFocus?: () => void
  onRetryCandidates?: () => void
  candidateLoadingText?: string
  candidatePartialFailureText?: string
  candidateFailureText?: string
  candidateEmptyText?: string
  candidateNoMatchText?: string
  retryLabel?: string
  pasteMode?: 'comma' | 'newline'
  commitOnComma?: boolean
  reorderable?: boolean
}

function sameItems(left: readonly string[], right: readonly string[]): boolean {
  return left.length === right.length && left.every((item, index) => item === right[index])
}

/** 字符串标签输入：输入内容随编辑即时写回；候选交互只在提供 candidates 时启用。 */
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
  candidates,
  candidateStatus,
  onCandidatesFocus,
  onRetryCandidates,
  candidateLoadingText,
  candidatePartialFailureText,
  candidateFailureText,
  candidateEmptyText,
  candidateNoMatchText,
  retryLabel,
  pasteMode = 'comma',
  commitOnComma = true,
  reorderable = false,
}: StringTagInputProps) {
  const inputRef = useRef<HTMLInputElement>(null)
  const [pending, setPending] = useState('')
  const [rejected, setRejected] = useState(false)
  const [open, setOpen] = useState(false)
  const [activeIndex, setActiveIndex] = useState(-1)
  const [tracked, setTracked] = useState<{
    value: readonly string[]
    emitted: readonly string[] | null
  }>({ value, emitted: null })

  if (!sameItems(value, tracked.value)) {
    const externallyChanged = !(tracked.emitted != null && sameItems(value, tracked.emitted))
    setTracked({ value, emitted: null })
    if (externallyChanged) {
      setPending('')
      setRejected(false)
    }
  }

  // Pending is also present as the last value so form codecs can validate it on submit.
  const pendingEntry = pending.trim()
  const hasPendingInValue = pendingEntry !== '' && value.at(-1) === pendingEntry
  const committed = hasPendingInValue ? value.slice(0, -1) : value
  const pendingError = pendingEntry && (rejected || error) ? validateEntry?.(pendingEntry, committed) : undefined
  const itemErrors = validateEntry
    ? committed.map((entry, index) => validateEntry(entry, committed.slice(0, index)))
    : undefined
  const localError = pendingError ?? itemErrors?.find(Boolean) ?? error ?? null
  const hasCandidates = candidates !== undefined
  const status = candidateStatus ?? {}
  const failed = status.failed ?? 0
  const total = status.total ?? 0
  const loading = status.loading === true
  const attempted = status.attempted === true
  const selected = new Set(committed)
  const search = pendingEntry.toLowerCase()
  const visibleCandidates = (candidates ?? []).filter((candidate) => {
    if (selected.has(candidate.name)) {
      return false
    }
    if (search === '') {
      return true
    }
    return candidate.name.toLowerCase().includes(search)
      || (candidate.description ?? '').toLowerCase().includes(search)
  })
  const effectiveActive = activeIndex >= 0 && activeIndex < visibleCandidates.length ? activeIndex : -1
  const showListbox = hasCandidates && open && !disabled

  useEffect(() => {
    setActiveIndex(-1)
  }, [candidates])

  const emit = (next: string[]) => {
    setTracked((current) => ({ ...current, emitted: next }))
    onChange(next)
  }

  const updatePending = (raw: string) => {
    const entry = raw.trim()
    setPending(raw)
    setRejected(false)
    setActiveIndex(-1)
    emit(entry === '' ? committed : [...committed, entry])
  }
  const commit = (raw = pending) => {
    const entry = raw.trim()
    setActiveIndex(-1)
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
  const selectCandidate = (candidate: TagCandidate) => {
    const entry = candidate.name.trim()
    if (entry === '') {
      return
    }
    setActiveIndex(-1)
    if (validateEntry?.(entry, committed)) {
      setPending(entry)
      setRejected(true)
      emit([...committed, entry])
      return
    }
    setPending('')
    setRejected(false)
    emit([...committed, entry])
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
  const commitPastedLines = (raw: string) => {
    const parts = raw.split(/\r\n|\r|\n/u).map((part) => part.trim()).filter(Boolean)
    const nextCommitted = [...committed]
    let firstRejected: string | null = null
    for (const part of parts) {
      if (validateEntry?.(part, nextCommitted)) {
        if (firstRejected === null) {
          firstRejected = part
        }
        continue
      }
      nextCommitted.push(part)
    }
    if (firstRejected !== null) {
      setPending(firstRejected)
      setRejected(true)
      emit([...nextCommitted, firstRejected])
      return
    }
    setPending('')
    setRejected(false)
    emit(nextCommitted)
  }
  const moveItem = (from: number, to: number) => {
    if (from === to || from < 0 || to < 0 || from >= committed.length || to >= committed.length) {
      return
    }
    const nextCommitted = [...committed]
    const [moved] = nextCommitted.splice(from, 1)
    if (moved === undefined) {
      return
    }
    nextCommitted.splice(to, 0, moved)
    setActiveIndex(-1)
    emit(pendingEntry ? [...nextCommitted, pendingEntry] : nextCommitted)
  }

  const handlePaste = (event: React.ClipboardEvent<HTMLInputElement>) => {
    if (disabled) {
      return
    }
    const raw = event.clipboardData?.getData('text/plain') ?? event.clipboardData?.getData('text') ?? ''
    if (raw === '') {
      return
    }
    if (pasteMode === 'newline' && /[\r\n]/u.test(raw)) {
      event.preventDefault()
      commitPastedLines(raw)
      return
    }
    if (pasteMode === 'comma' && raw.includes(',')) {
      event.preventDefault()
      commitPastedList(raw)
    }
  }

  const inputDisabled = disabled || (max != null && committed.length >= max)
  return (
    <div className="ui-string-tag-input">
      <TagInputField
        containerClassName={['ui-tag-input', disabled && 'is-disabled'].filter(Boolean).join(' ')}
        committed={committed}
        invalidItems={itemErrors?.map(Boolean)}
        inputValue={pending}
        isInvalid={Boolean(invalid || localError)}
        disabled={disabled}
        inputDisabled={inputDisabled}
        inputId={id}
        inputRef={inputRef}
        ariaLabel={label}
        placeholder={placeholder}
        localError={localError}
        describedBy={describedBy}
        onContainerClick={() => inputRef.current?.focus()}
        onFocus={() => {
          if (!inputDisabled) {
            onCandidatesFocus?.()
            if (hasCandidates) {
              setOpen(true)
            }
          }
        }}
        onPaste={handlePaste}
        onInputChange={(raw, event) => {
          if (event?.inputType === 'insertFromPaste' && !event.isComposing) {
            if (pasteMode === 'newline') {
              if (/[\r\n]/u.test(raw)) {
                commitPastedLines(raw)
                return
              }
              updatePending(raw)
              if (validateEntry) {
                commit(raw)
              }
              return
            }
            if (raw.includes(',')) {
              commitPastedList(raw)
              return
            }
            updatePending(raw)
            if (validateEntry) {
              commit(raw)
            }
            return
          }
          updatePending(raw)
        }}
        onKeyDown={(event) => {
          if (event.nativeEvent.isComposing || event.key === 'Process') {
            return
          }
          if (hasCandidates) {
            if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
              if (visibleCandidates.length === 0) {
                return
              }
              event.preventDefault()
              setOpen(true)
              const delta = event.key === 'ArrowDown' ? 1 : -1
              setActiveIndex((current) => {
                const base = current >= 0 && current < visibleCandidates.length
                  ? current
                  : delta > 0 ? -1 : visibleCandidates.length
                return (base + delta + visibleCandidates.length) % visibleCandidates.length
              })
              return
            }
            if (event.key === 'Escape' && showListbox) {
              event.preventDefault()
              event.stopPropagation()
              setOpen(false)
              setActiveIndex(-1)
              return
            }
            if (event.key === 'Enter') {
              event.preventDefault()
              if (effectiveActive >= 0) {
                selectCandidate(visibleCandidates[effectiveActive]!)
              } else {
                commit()
              }
              return
            }
          }
          if (event.key === 'Enter' || (commitOnComma && event.key === ',')) {
            event.preventDefault()
            commit()
            return
          }
          if (event.key === 'Backspace' && pending === '' && committed.length > 0) {
            event.preventDefault()
            const next = committed.slice(0, -1)
            setActiveIndex(-1)
            emit(next)
          }
        }}
        onBlur={() => {
          commit()
          setOpen(false)
          setActiveIndex(-1)
        }}
        onRemove={(index) => {
          const next = committed.filter((_, position) => position !== index)
          setActiveIndex(-1)
          emit(pendingEntry ? [...next, pendingEntry] : next)
        }}
        onMove={reorderable ? moveItem : undefined}
        inputRole={hasCandidates ? 'combobox' : undefined}
        inputAriaControls={showListbox ? `${id}-listbox` : undefined}
        inputAriaExpanded={hasCandidates ? showListbox : undefined}
        inputAriaActivedescendant={effectiveActive >= 0 ? `${id}-option-${effectiveActive}` : undefined}
        inputAriaAutocomplete={hasCandidates ? 'list' : undefined}
      />
      {showListbox && (
        <div className="ui-tag-candidates">
          {loading && (candidates?.length ?? 0) === 0 && candidateLoadingText && (
            <div className="ui-tag-candidate-status" role="status">{candidateLoadingText}</div>
          )}
          {failed > 0 && (
            <div className="ui-tag-candidate-status" role="status">
              <span>{failed >= total && total > 0 ? candidateFailureText : candidatePartialFailureText}</span>
              {onRetryCandidates && retryLabel && (
                <button type="button" className="ui-tag-candidate-retry" onMouseDown={(event) => event.preventDefault()} onClick={onRetryCandidates}>
                  {retryLabel}
                </button>
              )}
            </div>
          )}
          {visibleCandidates.length > 0 && (
            <ul role="listbox" id={`${id}-listbox`} aria-label={label}>
              {visibleCandidates.map((candidate, index) => (
                <li
                  key={candidate.name}
                  id={`${id}-option-${index}`}
                  role="option"
                  aria-selected={effectiveActive === index}
                  onMouseDown={(event) => event.preventDefault()}
                  onMouseEnter={() => setActiveIndex(index)}
                  onClick={() => selectCandidate(candidate)}
                >
                  <span className="ui-tag-candidate-name">{candidate.name}</span>
                  {candidate.description && (
                    <span className="ui-tag-candidate-description">{candidate.description}</span>
                  )}
                </li>
              ))}
            </ul>
          )}
          {attempted && !loading && visibleCandidates.length === 0 && (
            <div className="ui-tag-candidate-status" role="status">
              {(candidates?.length ?? 0) === 0 ? candidateEmptyText : candidateNoMatchText}
            </div>
          )}
        </div>
      )}
    </div>
  )
}
