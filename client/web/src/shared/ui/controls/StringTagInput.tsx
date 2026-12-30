import { useEffect, useRef, useState } from 'react'
import { TagInputField } from './TagInputField'
import './TagInput.css'

interface TagCandidate {
  name: string
  description?: string | null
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
  candidateEmptyText?: string
  candidateNoMatchText?: string
  reorderable?: boolean
}

function sameItems(left: readonly string[], right: readonly string[]): boolean {
  return left.length === right.length && left.every((item, index) => item === right[index])
}

/**
 * 字符串标签输入：有候选时输入只作检索草稿，仅存于本地 searchText。
 * 自由输入时草稿原文只存于 `value` 末位（`draftActive` 仅标记末位是草稿而非已提交标签），
 * 因此输入中的首尾空格不被剥离、光标不跳动，外部重置 `value` 时草稿同时失效。
 */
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
  candidateEmptyText,
  candidateNoMatchText,
  reorderable = false,
}: StringTagInputProps) {
  const inputRef = useRef<HTMLInputElement>(null)
  const [searchText, setSearchText] = useState('')
  const [draftActive, setDraftActive] = useState(false)
  const [rejected, setRejected] = useState(false)
  const [open, setOpen] = useState(false)
  const [activeIndex, setActiveIndex] = useState(-1)
  const lastEmittedRef = useRef(value)

  useEffect(() => {
    if (!sameItems(value, lastEmittedRef.current)) {
      lastEmittedRef.current = value
      setDraftActive(false)
      setRejected(false)
    }
  }, [value])

  const hasCandidates = candidates !== undefined
  const hasDraftInValue = !hasCandidates && draftActive
  const draftRaw = hasDraftInValue ? (value.at(-1) ?? '') : ''
  const committed = hasDraftInValue ? value.slice(0, -1) : value
  const inputValue = hasCandidates ? searchText : draftRaw
  const pendingEntry = inputValue.trim()
  const pendingError = pendingEntry && (rejected || error) ? validateEntry?.(pendingEntry, committed) : undefined
  const itemErrors = validateEntry
    ? committed.map((entry, index) => validateEntry(entry, committed.slice(0, index)))
    : undefined
  const localError = pendingError ?? itemErrors?.find(Boolean) ?? error ?? null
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
  // 达到上限后输入与候选一起关闭，已展开的列表不能继续添加。
  const inputDisabled = disabled || (max != null && committed.length >= max)
  const showCandidates = hasCandidates && open && !inputDisabled
    && (visibleCandidates.length > 0 || search !== '' || candidates.length === 0)
  const showListbox = showCandidates && visibleCandidates.length > 0

  useEffect(() => {
    setActiveIndex(-1)
  }, [candidates])

  const emit = (next: string[]) => {
    lastEmittedRef.current = next
    onChange(next)
  }

  const updatePending = (raw: string) => {
    setRejected(false)
    setActiveIndex(-1)
    if (hasCandidates) {
      setSearchText(raw)
      return
    }
    setDraftActive(raw !== '')
    emit(raw === '' ? committed : [...committed, raw])
  }
  const commit = (raw = inputValue) => {
    const entry = raw.trim()
    setActiveIndex(-1)
    if (entry === '') {
      setRejected(false)
      if (hasCandidates) {
        setSearchText('')
      } else {
        setDraftActive(false)
        if (hasDraftInValue) emit(committed)
      }
      return
    }
    if (hasCandidates) {
      const match = visibleCandidates.find((candidate) => candidate.name === entry)
      if (match) {
        selectCandidate(match)
      }
      return
    }
    if (validateEntry?.(entry, committed)) {
      setRejected(true)
      return
    }
    setDraftActive(false)
    setRejected(false)
    emit([...committed, entry])
  }
  const selectCandidate = (candidate: TagCandidate) => {
    setActiveIndex(-1)
    setSearchText('')
    setRejected(false)
    emit([...committed, candidate.name])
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
      setDraftActive(true)
      setRejected(true)
      emit([...nextCommitted, firstRejected])
      return
    }
    setDraftActive(false)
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
    emit(hasDraftInValue ? [...nextCommitted, draftRaw] : nextCommitted)
  }

  const handlePaste = (event: React.ClipboardEvent<HTMLInputElement>) => {
    if (disabled || hasCandidates) {
      return
    }
    const raw = event.clipboardData?.getData('text/plain') ?? event.clipboardData?.getData('text') ?? ''
    if (raw.includes(',')) {
      event.preventDefault()
      commitPastedList(raw)
    }
  }

  return (
    <div className="ui-string-tag-input">
      <TagInputField
        containerClassName={['ui-tag-input', disabled && 'is-disabled'].filter(Boolean).join(' ')}
        committed={committed}
        invalidItems={itemErrors?.map(Boolean)}
        inputValue={inputValue}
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
          if (!inputDisabled && hasCandidates) {
            setOpen(true)
          }
        }}
        onPaste={handlePaste}
        onInputChange={(raw, event) => {
          if (!hasCandidates && event?.inputType === 'insertFromPaste' && !event.isComposing) {
            if (raw.includes(',')) {
              commitPastedList(raw)
              return
            }
            if (validateEntry) {
              const entry = raw.trim()
              if (entry !== '' && validateEntry(entry, committed)) {
                updatePending(raw)
                setRejected(true)
                return
              }
              commit(raw)
              return
            }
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
            if (event.key === 'Escape' && showCandidates) {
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
          if (event.key === 'Enter' || (!hasCandidates && event.key === ',')) {
            event.preventDefault()
            commit()
            return
          }
          if (event.key === 'Backspace' && inputValue === '' && committed.length > 0) {
            event.preventDefault()
            const next = committed.slice(0, -1)
            setActiveIndex(-1)
            emit(next)
          }
        }}
        onBlur={() => {
          if (hasCandidates) {
            setSearchText('')
          } else {
            commit()
          }
          setOpen(false)
          setActiveIndex(-1)
        }}
        onRemove={(index) => {
          const next = committed.filter((_, position) => position !== index)
          setActiveIndex(-1)
          emit(hasDraftInValue ? [...next, draftRaw] : next)
        }}
        onMove={reorderable ? moveItem : undefined}
        inputRole={hasCandidates ? 'combobox' : undefined}
        inputAriaControls={showListbox ? `${id}-listbox` : undefined}
        inputAriaExpanded={hasCandidates ? showListbox : undefined}
        inputAriaActivedescendant={showListbox && effectiveActive >= 0 ? `${id}-option-${effectiveActive}` : undefined}
        inputAriaAutocomplete={hasCandidates ? 'list' : undefined}
      />
      {showCandidates && (
        <div className="ui-tag-candidates">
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
          {visibleCandidates.length === 0 && (
            <div className="ui-tag-candidate-status" role="status">
              {(candidates?.length ?? 0) === 0 ? candidateEmptyText : candidateNoMatchText}
            </div>
          )}
        </div>
      )}
    </div>
  )
}
