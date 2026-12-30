import { useId, type ReactNode } from 'react'
import { RepeatableItemCard } from '@/shared/ui/cards/RepeatableItemCard'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { KeyValueListField } from '@/shared/ui/controls/KeyValueListField'
import { NumberInput } from '@/shared/ui/controls/NumberInput'
import { Select } from '@/shared/ui/controls/Select'
import { StringTagInput } from '@/shared/ui/controls/StringTagInput'
import { mcpDraft, type Credential, type ServerDrafts } from './environment-server-drafts'
import { mcpSecretFieldPath, mcpServerFieldPath } from './environment-config-codec'
import { EnvironmentTextField } from './EnvironmentTextField'
import { inputLimits } from '@/shared/api/generated/contracts'

type Server = ServerDrafts['mcp'][number]

export function EnvironmentServerFields({ drafts, onChange, errorField, errorMessage, children }: {
  drafts: ServerDrafts
  onChange: (drafts: ServerDrafts) => void
  errorField: string | null
  errorMessage?: string
  children: ReactNode
}) {
  const { t } = useI18n()
  const servers = drafts.mcp
  const replace = (next: Server[]) => onChange({ ...drafts, mcp: next })
  const label = t('ai.environment.mcp.servers')
  return <div className="form-group env-servers">
    <FieldLabel>{label}</FieldLabel>
    {children}
    {servers.map((server, index) => <ServerCard key={server.uid} server={server} errorField={errorField} errorMessage={errorMessage}
      label={`${label} ${server.name.trim() || index + 1}`}
      update={(patch) => replace(servers.map((item) => item === server ? { ...item, ...patch } : item))}
      remove={() => replace(servers.filter((item) => item !== server))} />)}
    {servers.length >= inputLimits.mcpServers
      ? <p className="inline-hint">{t('ai.environment.mcp.serverLimit', { max: inputLimits.mcpServers })}</p>
      : null}
    <Button
      variant="secondary"
      disabled={servers.length >= inputLimits.mcpServers}
      onClick={() => replace([...servers, mcpDraft((servers.at(-1)?.uid ?? -1) + 1)])}>
      {t('ai.environment.mcp.add')}
    </Button>
  </div>
}

function ServerCard({ server, label, errorField, errorMessage, update, remove }: {
  server: Server
  label: string
  errorField: string | null
  errorMessage?: string
  update: (patch: Partial<Server>) => void
  remove: () => void
}) {
  const { t } = useI18n()
  const id = useId()
  const path = mcpServerFieldPath(server.name)
  const fieldError = (field: string) => errorMessage && (errorField === `${path}.${field}` || !!errorField?.startsWith(`${path}.${field}[`))
    ? errorMessage
    : undefined
  const typeError = fieldError('type')
  const title = server.name.trim() || t('ai.environment.server.unnamed')
  const http = server.type === 'http'
  const nameField = <EnvironmentTextField label={t('ai.environment.server.name')} required value={server.name}
    readOnly={server.saved} error={errorField === path ? errorMessage : undefined}
    onChange={(e) => update({ name: e.target.value })} />

  return <RepeatableItemCard title={title} label={label} enable={{
    label: t('ai.environment.server.enabled'), accessibleName: t('ai.environment.server.enableNamed', { name: title }),
    checked: server.enabled, onChange: (enabled) => update({ enabled }),
  }} removeLabel={t('ai.environment.server.remove', { name: server.name.trim() || label })} onRemove={remove}>
      <div className="env-server-pair">
        {nameField}
        <div className="form-group">
          <FieldLabel htmlFor={id}>{t('ai.environment.mcp.type')}</FieldLabel>
          <Select id={id} value={server.type} onChange={(type) => update({ type })}
            aria-invalid={!!typeError} aria-describedby={typeError ? `${id}-error` : undefined} options={[
            { value: 'stdio', label: t('ai.environment.mcp.stdio') },
            { value: 'http', label: t('ai.environment.mcp.http') },
          ]} />
          {typeError && <FieldError id={`${id}-error`} role="alert">{typeError}</FieldError>}
        </div>
      </div>
      <EnvironmentTextField label={t('ai.environment.mcp.description')} value={server.description}
        placeholder={t('ai.environment.mcp.descriptionPlaceholder')} error={fieldError('description')}
        onChange={(e) => update({ description: e.target.value })} />
      {http ? <EnvironmentTextField required label="URL" value={server.url} placeholder="https://mcp.example.com/mcp"
        error={fieldError('url')} onChange={(e) => update({ url: e.target.value })} /> : <EnvironmentTextField required
        label={t('ai.environment.server.command')} value={server.command} spellCheck={false} error={fieldError('command') ?? fieldError('args')}
        placeholder="npx -y @modelcontextprotocol/server-github"
        onChange={(e) => update({ command: e.target.value })} />}
      <div className={http ? undefined : 'env-server-pair'}>
        {!http && <EnvironmentTextField label={t('ai.environment.mcp.cwd')} value={server.cwd} placeholder="~"
          error={fieldError('cwd')} onChange={(e) => update({ cwd: e.target.value })} />}
        <div className="form-group">
          <FieldLabel htmlFor={`${id}-timeout`}>{t('ai.environment.mcp.timeoutSeconds')}</FieldLabel>
          <NumberInput
            id={`${id}-timeout`}
            min={1}
            max={3600}
            step={1}
            placeholder="120"
            value={server.timeoutSeconds}
            invalid={Boolean(fieldError('timeoutSeconds'))}
            aria-describedby={fieldError('timeoutSeconds') ? `${id}-timeout-error` : undefined}
            onChange={(timeoutSeconds) => update({ timeoutSeconds })}
          />
          {fieldError('timeoutSeconds') && (
            <FieldError id={`${id}-timeout-error`} role="alert">{fieldError('timeoutSeconds')}</FieldError>
          )}
        </div>
      </div>
      <Credentials server={server} errorField={errorField} errorMessage={errorMessage}
        onChange={(credentials) => update({ credentials })} />
      {(['includeTools', 'excludeTools'] as const).map((field) => {
        const text = t(`ai.environment.mcp.${field}`)
        const error = fieldError(field)
        return <div className="form-group" key={field}>
          <FieldLabel htmlFor={`${id}-${field}`} help={field === 'includeTools' ? t('ai.environment.mcp.includeToolsHelp') : undefined}>{text}</FieldLabel>
          <StringTagInput id={`${id}-${field}`} label={text} value={server[field]} error={error}
            validateEntry={(entry, previous) => previous.includes(entry) ? t('ai.environment.mcp.duplicateTool', { entry }) : undefined}
            onChange={(value) => update({ [field]: value })} />
        </div>
      })}
  </RepeatableItemCard>
}

function Credentials({ server, errorField, errorMessage, onChange }: {
  server: ReturnType<typeof mcpDraft>
  errorField: string | null
  errorMessage?: string
  onChange: (credentials: Credential[]) => void
}) {
  const { t } = useI18n()
  const { credentials } = server
  const kind = server.type === 'stdio' ? 'env' : 'headers'
  const title = t(`ai.environment.mcp.${kind}`)
  function update(row: Credential, patch: Partial<Credential>) {
    onChange(credentials.map((item) => item === row ? { ...row, ...patch } : item))
  }
  const valueLabel = t('ai.environment.mcp.value')
  const keyLabel = t('ai.environment.mcp.key')
  return <KeyValueListField label={title} addLabel={t(kind === 'env' ? 'ai.environment.mcp.addEnv' : 'ai.environment.mcp.addHeader')}
    onAdd={() => onChange([...credentials, { id: (credentials.at(-1)?.id ?? -1) + 1, kind, key: '', value: '' }])}
    rows={credentials.filter((row) => row.kind === kind).map((row) => {
      const saved = row.configured !== undefined
      const error = errorMessage && errorField === mcpSecretFieldPath(server.name, row.id) ? errorMessage : undefined
      const invalid = Boolean(error)
      return {
        id: row.id,
        keyInput: { 'aria-label': keyLabel, placeholder: keyLabel, required: true, value: row.key, readOnly: saved,
          invalid: invalid && !saved, onChange: (e) => update(row, { key: e.target.value }) },
        valueInput: { 'aria-label': valueLabel, type: 'password', autoComplete: 'new-password', required: !saved,
          placeholder: saved ? t(row.configured ? 'ai.environment.mcp.saved' : 'ai.environment.mcp.notSet') : valueLabel,
          value: row.value, invalid, onChange: (e) => update(row, { value: e.target.value }) },
        errorMessage: error,
        removeLabel: t('ai.environment.server.remove', { name: row.key.trim() || title }),
        onRemove: () => onChange(credentials.filter((item) => item !== row)),
      }
    })} />
}
