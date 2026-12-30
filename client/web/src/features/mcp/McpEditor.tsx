import { useState } from 'react'
import { ApiError } from '@/shared/api/client'
import type { McpServerDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { EnvironmentConfigValidationError } from '@/shared/lib/config-validation'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { useUnsavedChangesConfirmation } from '@/shared/ui/overlays/useUnsavedChangesConfirmation'
import { McpFields } from './McpFields'
import { mcpDraft, serverConfig } from './mcp-draft'
import { mcpService } from '@/shared/api/mcp-service'

export function McpEditor({ server, onClose, refresh }: {
  server?: McpServerDTO
  onClose: () => void
  refresh: () => Promise<void>
}) {
  const { t } = useI18n()
  const [initial] = useState(() => mcpDraft(server))
  const [draft, setDraft] = useState(initial)
  const [pending, setPending] = useState(false)
  const [confirm, setConfirm] = useState(false)
  const [failure, setFailure] = useState<{ field: string | null; message: string } | null>(null)
  const { requestClose, confirmation } = useUnsavedChangesConfirmation(draft !== initial, pending, onClose)
  const saveLabel = t(server ? 'ai.environment.form.save' : 'ai.environment.form.create')

  // Keep write-only values local to this dialog, never in the mutation cache.
  async function save(confirmed: boolean) {
    if (pending) return
    setConfirm(false)
    try {
      const data = serverConfig(draft)
      if (server && !confirmed && (initial.command !== draft.command || initial.url !== draft.url
        || initial.type !== draft.type || initial.cwd !== draft.cwd || draft.savedKeys.some(({ kind, key }) =>
          data.secretPatch?.[kind]?.[key]?.operation === 'CLEAR'))) {
        setConfirm(true)
        return
      }
      setPending(true)
      if (server) await mcpService.update(server.id, { ...data, expectedVersion: server.version })
      else await mcpService.create(data)
      onClose()
      void refresh()
    } catch (error) {
      if (error instanceof EnvironmentConfigValidationError) {
        const field = error.field
        const message = t(field === 'name' ? 'mcp.invalidName' : field === 'config.url' ? 'ai.environment.mcp.invalidUrl'
          : field.startsWith('secretPatch.') ? 'ai.environment.mcp.invalidSecrets' : 'ai.environment.mcp.invalidServers')
        setFailure({ field, message })
      } else {
        const conflict = error instanceof ApiError && error.status === 409
        setFailure({ field: null, message: t(conflict ? 'mcp.saveConflict' : 'ai.common.operationFailed') })
        if (conflict) void refresh()
      }
    } finally {
      setPending(false)
    }
  }

  return <Dialog className="modal-touch-target mcp-editor" pending={pending} onClose={requestClose}
    title={server ? t('mcp.edit', { name: server.name }) : t('ai.environment.mcp.add')}>
    <form className="modal-card-form" noValidate onSubmit={event => { event.preventDefault(); void save(false) }}>
      <div className="mcp-scroll">
        <fieldset className="modal-body" disabled={pending} inert={pending}>
          <McpFields server={draft} errorField={failure?.field ?? null} errorMessage={failure?.message}
            update={patch => { setFailure(null); setDraft(current => ({ ...current, ...patch })) }} />
        </fieldset>
      </div>
      {failure && !failure.field && <FieldError role="alert">{failure.message}</FieldError>}
      <div className="modal-footer">
        <Button variant="secondary" onClick={requestClose} disabled={pending}>{t('shared.cancel')}</Button>
        <Button type="submit" loading={pending}>{saveLabel}</Button>
      </div>
    </form>
    <ConfirmActionModal className="modal-touch-target" pending={pending} onClose={() => setConfirm(false)}
      modal={confirm ? {
        title: t('ai.environment.mcp.confirmTitle'), description: t('ai.environment.mcp.confirmDescription'),
        confirmLabel: saveLabel, tone: 'danger', onConfirm: () => void save(true),
      } : null} />
    {confirmation}
  </Dialog>
}
