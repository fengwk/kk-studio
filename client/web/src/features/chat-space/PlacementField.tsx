import { useId } from 'react'
import { Link, useLocation } from 'react-router'
import { useI18n } from '@/shared/i18n'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import type { PlacementChoices } from './useSpacePlacementOptions'
import './placement-field.css'

const fields = {
  agent: {
    label: 'chatSpace.scheduleAgent', placeholder: 'chatSpace.scheduleChooseAgent',
    empty: 'chatSpace.sessionNoAgent', settings: 'chatSpace.openAgentSettings', to: '/settings/agents',
  },
  environment: {
    label: 'chatSpace.scheduleEnvironment', placeholder: 'chatSpace.scheduleChooseEnvironment',
    empty: 'chatSpace.sessionNoEnvironment', settings: 'chatSpace.openEnvironmentSettings', to: '/settings/environments',
  },
} as const

/** A failed or pending lookup is not evidence that the user needs to configure a resource. */
export function PlacementField({ kind, choices, value, onChange, disabled }: {
  kind: keyof typeof fields
  choices: PlacementChoices
  value: string
  onChange: (value: string) => void
  disabled?: boolean
}) {
  const id = useId()
  const { t } = useI18n()
  const { pathname, search, hash } = useLocation()
  const field = fields[kind]
  const empty = choices.status === 'success' && choices.options.length === 0
  return <div className="form-group">
    <FieldLabel htmlFor={id} required>{t(field.label)}</FieldLabel>
    <Select id={id} required value={value} options={choices.options} placeholder={t(field.placeholder)}
      aria-describedby={empty ? id + '-hint' : undefined} disabled={disabled || choices.status !== 'success' || empty}
      onChange={next => { if (next !== value) onChange(next) }} />
    {empty && <p id={id + '-hint'} className="inline-hint">{t(field.empty)}{' '}
      <Link className="placement-setup-link" to={field.to} state={{ from: pathname + search + hash }}>{t(field.settings)}</Link>
    </p>}
  </div>
}
