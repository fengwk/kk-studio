import { useQuery } from '@tanstack/react-query'
import { useRef, useState, type FormEvent } from 'react'
import { ApiError, request } from '@/shared/api/client'
import type { WorkspaceDTO, WorkspacePatchDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { Select } from '@/shared/ui/controls/Select'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { NameDialog } from '@/shared/ui/overlays/NameDialog'
import { workspaceAdminApi } from './workspace-admin-api'

type DialogActions = { refresh: () => Promise<void>; onClose: () => void }
const invalidTitle = (title: string) => title.length > 256 || /\p{Cc}/u.test(title)

export function CreateWorkspaceDialog({ refresh, onClose }: DialogActions) {
  const { t } = useI18n()
  const requestKeys = useRef(new Map<string, string>())
  const [rootFolderName] = useState(() => t('settings.workspaces.rootFolder'))
  return <NameDialog title={t('settings.workspaces.create')} onCancel={onClose}
    validate={title => invalidTitle(title) ? t('settings.workspaces.invalidTitle') : undefined}
    onConfirm={async title => {
      // Replaying a submitted name in this dialog must keep its original request key.
      const key = requestKeys.current.get(title) ?? createUuid()
      requestKeys.current.set(title, key)
      try {
        await workspaceAdminApi.create({ title, rootFolderName }, key)
      } catch (error) {
        const message = error instanceof ApiError && error.reason === 'WORKSPACE_TITLE_EXISTS'
          ? t('settings.workspaces.titleExists')
          : error instanceof ApiError && (error.status === undefined || error.status >= 500)
            ? t('settings.workspaces.createUnknown') : t('shared.requestFailed')
        throw new Error(message, { cause: error })
      } finally {
        await refresh()
      }
      onClose()
    }} />
}

export function EditWorkspaceDialog({ workspace, refresh, onClose }: DialogActions & { workspace: WorkspaceDTO }) {
  const { t } = useI18n()
  const agents = useQuery({ queryKey: ['workspace-agent-summaries'], queryFn: ({ signal }) => request('GET /api/platform/agent-summaries', {}, { signal }) })
  const environments = useQuery({ queryKey: ['workspace-environment-summaries'], queryFn: ({ signal }) => request('GET /api/platform/environment-summaries', {}, { signal }) })
  const [title, setTitle] = useState(workspace.title)
  const wasArchived = workspace.archivedAt != null
  const [archived, setArchived] = useState(wasArchived)
  const [agent, setAgent] = useState(workspace.defaultAgentName ?? '')
  const [environment, setEnvironment] = useState(workspace.defaultEnvironmentId ?? '')
  const [yolo, setYolo] = useState(workspace.defaultYoloEnabled)
  const [error, setError] = useState('')
  const [pending, setPending] = useState(false)
  const [stale, setStale] = useState(false)
  const noDefault = { label: t('settings.workspaces.noDefault'), value: '' }
  // The dialog edits a snapshot; background list refreshes must never advance its expectedVersion.
  const patch: WorkspacePatchDTO = { expectedVersion: workspace.version }
  if (title.trim() !== workspace.title) patch.title = title.trim()
  if (archived !== wasArchived) patch.archived = archived
  if (agent !== (workspace.defaultAgentName ?? '')) patch.defaultAgentName = agent || null
  if (environment !== (workspace.defaultEnvironmentId ?? '')) patch.defaultEnvironmentId = environment || null
  if (yolo !== workspace.defaultYoloEnabled) patch.defaultYoloEnabled = yolo
  const canSave = !stale && Object.keys(patch).length > 1

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!canSave || pending) return
    if (!title.trim() || invalidTitle(title.trim())) {
      setError(!title.trim() ? t('controls.nameRequired') : t('settings.workspaces.invalidTitle'))
      return
    }
    setPending(true)
    setError('')
    try {
      await workspaceAdminApi.patch(workspace.id, patch)
    } catch (failure) {
      if (failure instanceof ApiError && failure.code === 'version_conflict') {
        setStale(true)
        setError(t('settings.workspaces.versionConflict'))
      } else {
        setError(failure instanceof ApiError && failure.reason === 'WORKSPACE_TITLE_EXISTS'
          ? t('settings.workspaces.titleExists') : t('shared.requestFailed'))
      }
      return
    } finally {
      await refresh()
      setPending(false)
    }
    onClose()
  }

  return <Dialog title={t('settings.workspaces.editTitle', { name: workspace.title })} pending={pending} onClose={onClose}
    className="modal-touch-target" initialFocusSelector="input[name=title]">
    <form className="modal-body workspace-settings-fields" onSubmit={event => void submit(event)}>
      <div className="settings-field">
        <label className="settings-field-label" htmlFor="workspace-settings-title">{t('controls.name')}</label>
        <TextInput id="workspace-settings-title" name="title" value={title} disabled={pending} onChange={event => setTitle(event.target.value)} />
      </div>
      <div className="settings-field">
        <label className="settings-field-label" htmlFor="workspace-settings-agent">{t('settings.workspaces.defaultAgent')}</label>
        <Select id="workspace-settings-agent" value={agent} onChange={setAgent} disabled={pending || !agents.isSuccess}
          options={[noDefault, ...(agents.data ?? []).map(item => ({ label: item.name, value: item.name }))]} />
      </div>
      <div className="settings-field">
        <label className="settings-field-label" htmlFor="workspace-settings-environment">{t('settings.workspaces.defaultEnvironment')}</label>
        <Select id="workspace-settings-environment" value={environment} onChange={setEnvironment} disabled={pending || !environments.isSuccess}
          options={[noDefault, ...(environments.data ?? []).map(item => ({ label: item.name, value: item.id }))]} />
      </div>
      {(agents.isError || environments.isError) && <StateBlock tone="danger" title={t('settings.workspaces.defaultsLoadError')}
        action={<Button disabled={pending} onClick={() => {
          if (agents.isError) void agents.refetch()
          if (environments.isError) void environments.refetch()
        }}>{t('settings.retry')}</Button>} />}
      <Checkbox checked={yolo} onChange={setYolo} disabled={pending} label={t('settings.workspaces.defaultYolo')} />
      <Checkbox checked={archived} onChange={setArchived} disabled={pending} label={t('settings.workspaces.archive')} />
      {error && <FieldError role="alert">{error}</FieldError>}
      <div className="modal-footer">
        <Button variant="secondary" disabled={pending} onClick={onClose}>{t('shared.cancel')}</Button>
        <Button type="submit" loading={pending} disabled={!canSave}>{t('settings.save')}</Button>
      </div>
    </form>
  </Dialog>
}
