import { useRef } from 'react'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextArea } from '@/shared/ui/controls/TextArea'
import { TextInput } from '@/shared/ui/controls/TextInput'
import type { McpSecretDraft } from './environment-config-codec'

const EXAMPLE = '{\n  "example": { "type": "http", "url": "https://mcp.example.com/mcp" }\n}'

export function EnvironmentMcpFields({ servers, onServersChange, secrets, onSecretsChange, editing }: {
  servers: string
  onServersChange: (value: string) => void
  secrets: McpSecretDraft[]
  onSecretsChange: (value: McpSecretDraft[]) => void
  editing: boolean
}) {
  const { t } = useI18n()
  const nextId = useRef(0)

  function update(id: number, patch: Partial<McpSecretDraft>) {
    onSecretsChange(secrets.map((row) => row.id === id ? { ...row, ...patch } : row))
  }

  return <details className="env-mcp-fields">
    <summary>{t('ai.environment.mcp.servers')}</summary>
    <div className="env-config-lsp">
      <p className="field-help">{t('ai.environment.mcp.hint')}</p>
      <TextArea aria-label={t('ai.environment.mcp.servers')} rows={5} value={servers} spellCheck={false}
        placeholder={EXAMPLE} onChange={(event) => onServersChange(event.target.value)} />
      {secrets.map((row) => <fieldset className="env-mcp-secret" key={row.id}>
        <legend>{t('ai.environment.mcp.secret')}</legend>
        <label className="form-group">
          <FieldLabel>{t('ai.environment.mcp.serverId')}</FieldLabel>
          <TextInput value={row.server} onChange={(event) => update(row.id, { server: event.target.value })} />
        </label>
        <Select aria-label={t('ai.environment.mcp.kind')} value={row.kind} options={[
          { value: 'env', label: t('ai.environment.mcp.env') },
          { value: 'headers', label: t('ai.environment.mcp.header') },
        ]} onChange={(value) => update(row.id, { kind: value === 'env' ? 'env' : 'headers' })} />
        <label className="form-group">
          <FieldLabel>{t('ai.environment.mcp.key')}</FieldLabel>
          <TextInput value={row.key} onChange={(event) => update(row.id, { key: event.target.value })} />
        </label>
        {editing && <Select aria-label={t('ai.environment.mcp.operation')} value={row.clear ? 'clear' : 'set'} options={[
          { value: 'set', label: t('ai.environment.mcp.set') },
          { value: 'clear', label: t('ai.environment.mcp.clear') },
        ]} onChange={(value) => update(row.id, { clear: value === 'clear', value: '' })} />}
        {!row.clear && <label className="form-group">
          <FieldLabel>{t('ai.environment.mcp.value')}</FieldLabel>
          <TextInput type="password" autoComplete="new-password" value={row.value}
            onChange={(event) => update(row.id, { value: event.target.value })} />
        </label>}
        <Button variant="secondary" size="compact" onClick={() => onSecretsChange(secrets.filter((item) => item.id !== row.id))}>
          {t('ai.environment.mcp.removeChange')}
        </Button>
      </fieldset>)}
      <Button variant="secondary" onClick={() => onSecretsChange([...secrets, {
        id: nextId.current++, server: '', kind: 'env', key: '', value: '', clear: false,
      }])}>{t('ai.environment.mcp.addChange')}</Button>
    </div>
  </details>
}
