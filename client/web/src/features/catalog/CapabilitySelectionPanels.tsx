import { ChevronDown, ChevronUp } from 'lucide-react'
import { useId, useLayoutEffect, useRef, useState } from 'react'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { useFieldErrorId } from '@/shared/ui/controls/field-error'
import type { CapabilityOption } from '@/features/catalog/agent-capability-candidates'
import { useI18n } from '@/shared/i18n'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import './capability-picker.css'
import { OptionGroup } from '@/shared/ui/controls/OptionGroup'

export interface CapabilityDirectory {
  status: 'loading' | 'error' | 'ready'
  retry: () => void
}

export function CapabilitySelectionPanel({
  label, searchLabel, options, selected, emptyText, directory, error, onToggle,
}: {
  label: string
  searchLabel: string
  options: CapabilityOption[]
  selected: string[]
  emptyText: string
  directory?: CapabilityDirectory
  error?: string
  onToggle: (value: string) => void
}) {
  const { t } = useI18n()
  const errorId = useFieldErrorId(error)
  const [search, setSearch] = useState('')
  const [selectedOnly, setSelectedOnly] = useState(false)
  const checkedValues = new Set(selected)
  const status = directory?.status ?? 'ready'
  const empty = !options.some((option) => !option.missing)
  const term = search.trim().toLocaleLowerCase()
  const groups = new Map<string, CapabilityOption[]>()
  for (const option of options) {
    if (selectedOnly && !checkedValues.has(option.value)) continue
    if (term && !`${option.group ?? ''} ${option.name} ${option.description ?? ''}`.toLocaleLowerCase().includes(term)) continue
    const group = option.group ?? ''
    const items = groups.get(group) ?? []
    items.push(option)
    groups.set(group, items)
  }

  return (
    <fieldset
      className={`form-group capability-picker${error ? ' is-error' : ''}`}
      aria-describedby={errorId}
    >
      <legend>{label}</legend>
        <div className="capability-selection-panel">
          {error ? <FieldError id={errorId}>{error}</FieldError> : null}
          <TextInput
            type="search"
            aria-label={searchLabel}
            placeholder={searchLabel}
            value={search}
            onChange={(event) => setSearch(event.target.value)}
            onKeyDown={(event) => { if (event.key === 'Enter') event.preventDefault() }}
          />
          <div className="capability-filter">
            <Button size="compact" variant="secondary" aria-pressed={!selectedOnly} onClick={() => setSelectedOnly(false)}>
              {t('ai.catalog.form.allCapabilities')}
            </Button>
            <Button size="compact" variant="secondary" aria-pressed={selectedOnly} onClick={() => setSelectedOnly(true)}>
              {t('ai.catalog.form.selectedCapabilities')}
            </Button>
          </div>
          {status === 'loading' ? <LoadingIndicator label={t('ai.common.loadingResources')} /> : null}
          {status === 'error' ? (
            <div className="inline-hint" role="alert">
              {t('ai.common.resourceLoadFailed')}{' '}
              <Button variant="secondary" onClick={directory?.retry}>{t('shared.retry')}</Button>
            </div>
          ) : null}
          {status === 'ready' && empty ? <div className="inline-hint" role="status">{emptyText}</div> : null}
          {groups.size === 0 && status === 'ready' && (!empty || options.length > 0) ? (
            <div className="inline-hint" role="status">{t('ai.catalog.form.noMatchingCapabilities')}</div>
          ) : null}
          {[...groups].map(([group, items]) => (
            <section className="capability-group" key={group} aria-label={group || undefined}>
              {group ? items[0].groupReady !== undefined
                ? <OptionGroup group={{ id: group, label: group, ready: items[0].groupReady }}>{null}</OptionGroup>
                : <h4 className="capability-group-heading">{group}</h4> : null}
              {items.map(option => <CapabilityChoice key={option.value} option={option}
                checked={checkedValues.has(option.value)} ready={status === 'ready'} onToggle={onToggle} />)}
            </section>
          ))}
        </div>
    </fieldset>
  )
}

/** Keep the choice and its documentation separate so reading more never changes selection. */
function CapabilityChoice({ option, checked, ready, onToggle }: {
  option: CapabilityOption; checked: boolean; ready: boolean; onToggle: (value: string) => void
}) {
  const { t } = useI18n()
  const detailsId = useId()
  const [expanded, setExpanded] = useState(false)
  const missing = ready && option.missing
  const stateClass = missing ? ' is-offline is-missing' : option.offline && !option.missing ? ' is-offline' : ''
  const description = option.description?.trim() ?? ''
  const summary = description.split('\n', 1)[0]
  const nameRef = useRef<HTMLElement>(null)
  const summaryRef = useRef<HTMLSpanElement>(null)
  const [clipped, setClipped] = useState(false)
  const multiline = summary !== description

  useLayoutEffect(() => {
    if (expanded || multiline) return
    const elements = [nameRef.current, summaryRef.current].filter((item) => item !== null)
    const measure = () => setClipped(elements.some((item) => item.scrollWidth > item.clientWidth))
    measure()
    const observer = new ResizeObserver(measure)
    elements.forEach((item) => observer.observe(item))
    return () => observer.disconnect()
  }, [expanded, multiline, option.name, summary])

  return <div className={`capability-choice${checked ? ' is-selected' : ''}${stateClass}`}>
    <Checkbox className="capability-option" disabled={Boolean(option.issue) && !checked} invalid={Boolean(option.issue) && checked} aria-describedby={[summary && !expanded ? `${detailsId}-summary` : '', option.issue ? `${detailsId}-issue` : ''].filter(Boolean).join(' ') || undefined} checked={checked} onChange={() => onToggle(option.value)}>
      <span className="capability-option-body">
        <span className="capability-option-heading">
          <code ref={nameRef} className="capability-name" title={option.name}>{option.name}</code>
          {missing && <span className="capability-option-status">{t('ai.catalog.form.unavailable')}</span>}
          {option.offline && !option.missing && <span className="capability-option-status">{t('ai.catalog.form.offline')}</span>}
        </span>
        {summary && !expanded && (
          <span ref={summaryRef} id={`${detailsId}-summary`} className="capability-option-description" aria-hidden="true">{summary}</span>
        )}
      </span>
    </Checkbox>
    {option.issue && <span id={`${detailsId}-issue`} className="inline-hint" role={checked ? 'alert' : undefined}>{option.issue}</span>}
    {(multiline || clipped || expanded) && <>
      <IconButton
        className="capability-details-toggle"
        label={t('ai.catalog.form.capabilityDetails')}
        size="compact"
        aria-controls={description ? detailsId : undefined}
        aria-expanded={expanded}
        onClick={() => setExpanded(!expanded)}
      >
        {expanded ? <ChevronUp aria-hidden="true" /> : <ChevronDown aria-hidden="true" />}
      </IconButton>
      {description && <p className="capability-details" id={detailsId} hidden={!expanded}>{description}</p>}
    </>}
  </div>
}
