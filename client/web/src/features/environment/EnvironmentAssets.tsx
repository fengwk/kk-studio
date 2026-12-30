import type { ReactNode } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ArrowDown, ArrowUp } from 'lucide-react'
import { useI18n } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { environmentService } from './environment-service'
import type { VariableDraft } from './environment-config-codec'
import './environment-assets.css'

interface AssetListProps {
  kind: 'mcp' | 'packages'
  ids: string[]
  onChange: (ids: string[]) => void
}

function AssetList({ kind, ids, onChange }: AssetListProps) {
  const { t } = useI18n()
  const title = t(`ai.environment.form.${kind}`)
  const options = useQuery({
    queryKey: [...queryKeys.environments.all, kind],
    queryFn: ({ signal }) => kind === 'mcp'
      ? environmentService.listMcpServers(signal)
      : environmentService.listSkillPackages(signal),
    select: items => new Map(items.map(item => [item.id, item.name])),
  })
  const ordered = [...new Set([...ids, ...options.data?.keys() ?? []])]
  function move(index: number, step: number) {
    const next = [...ids]
    next.splice(index + step, 0, ...next.splice(index, 1))
    onChange(next)
  }
  return (
    <div className="form-group" role="group" aria-label={title}>
      <span className="field-label">{title}</span>
      {options.isError && <div className="env-asset-row">
        <FieldError role="alert">{options.error.message}</FieldError>
        <Button variant="secondary" onClick={() => void options.refetch()}>{t('shared.retry')}</Button>
      </div>}
      {options.isPending && <span className="field-help">{t('ai.environment.loading')}</span>}
      {options.isSuccess && !ordered.length && <span className="field-help">{t('ai.environment.form.empty')}</span>}
      {ordered.map((id, index) => {
        const checked = index < ids.length
        const name = options.data?.get(id) ?? `#${id}`
        return <div className="env-asset-row" key={id}>
          <Checkbox checked={checked} label={name}
            onChange={selected => onChange(selected ? [...ids, id] : ids.filter(item => item !== id))} />
          {checked && ids.length > 1 && <>
            <Button size="compact" variant="secondary" aria-label={t('ai.environment.form.up', { name })}
              disabled={!index} onClick={() => move(index, -1)}><ArrowUp size={14} /></Button>
            <Button size="compact" variant="secondary" aria-label={t('ai.environment.form.down', { name })}
              disabled={index === ids.length - 1} onClick={() => move(index, 1)}><ArrowDown size={14} /></Button>
          </>}
        </div>
      })}
    </div>
  )
}

interface EnvironmentAssetsProps {
  variables: VariableDraft[]
  onVariables: (rows: VariableDraft[]) => void
  errorField: string | null
  mcpServerIds: string[]
  onServers: (ids: string[]) => void
  skillPackageIds: string[]
  onPackages: (ids: string[]) => void
  children: ReactNode
}

export function EnvironmentAssets({ variables, onVariables, errorField, mcpServerIds, onServers,
  skillPackageIds, onPackages, children }: EnvironmentAssetsProps) {
  const { t } = useI18n()
  const title = t('ai.environment.form.variables')
  return <>
    <div className="form-group" role="group" aria-label={title}>
      <span className="field-label">{title}</span>
      {variables.map((row, index) => {
        const invalid = errorField === `variables[${index}]`
        function update(change: Partial<VariableDraft>) {
          onVariables(variables.map(item => item === row ? { ...row, ...change } : item))
        }
        return <div key={index}>
          <div className="env-asset-row">
            <TextInput aria-label={t('ai.environment.form.key')} placeholder={t('ai.environment.form.key')}
              value={row.name} readOnly={row.saved} invalid={invalid} maxLength={256}
              onChange={event => update({ name: event.target.value })} />
            <TextInput aria-label={t('ai.environment.form.value')} type="password" autoComplete="new-password"
              placeholder={t(row.saved ? 'ai.environment.form.keep' : 'ai.environment.form.value')}
              value={row.value ?? ''} invalid={invalid} maxLength={4096}
              onChange={event => update({ value: row.saved && !event.target.value ? null : event.target.value })} />
            <Button variant="secondary" size="compact" danger onClick={() => onVariables(variables.filter(item => item !== row))}>
              {t('ai.environment.form.remove')}
            </Button>
          </div>
          {invalid && <FieldError role="alert">{t('ai.environment.form.invalidVariable')}</FieldError>}
        </div>
      })}
      <Button variant="secondary" disabled={variables.length >= 64}
        onClick={() => onVariables([...variables, { name: '', value: '' }])}>{t('ai.environment.form.addVariable')}</Button>
    </div>
    <AssetList kind="mcp" ids={mcpServerIds} onChange={onServers} />
    {children}
    <AssetList kind="packages" ids={skillPackageIds} onChange={onPackages} />
  </>
}
