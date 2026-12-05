import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { createUuid } from '@/shared/lib/uuid'
import { bindTempAttachmentUpload } from '@/platform/mux/temp-attachments'
import { TempFileError } from '@/platform/mux/tempFile'
import { useApplicationEvents } from '@/shared/app-events'
import { agentService } from '@/shared/api/agent-service'
import { ApiError } from '@/shared/api/client'
import type { ChatSpaceSessionCreateDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { Select } from '@/shared/ui/controls/Select'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { workspaceKeys } from './queries'
import { isAbsoluteSessionCwd } from './session-creation'
import { listChatSpaceAgents, listChatSpaceEnvironments } from './workspace-api'

type SessionAttachment = {
  operationId: string
  file: File
  environmentId: string
  cwd: string
  status: 'uploading' | 'ready' | 'failed'
  progress: number
  receiptId?: string
  error?: string
}

export function SessionCreationDialog({ spaceId, userId, groupId, onCreate, onCancel }: {
  spaceId: string
  userId: string
  groupId?: string
  onCreate: (body: ChatSpaceSessionCreateDTO, idempotencyKey: string) => Promise<void>
  onCancel: () => void
}) {
  const { t } = useI18n()
  const events = useApplicationEvents()
  const errorId = useId()
  const creationKey = useRef(createUuid())
  const uploadControllers = useRef(new Map<string, AbortController>())
  const environments = useQuery({
    queryKey: [...workspaceKeys.space(spaceId), 'environments'],
    queryFn: ({ signal }) => listChatSpaceEnvironments(spaceId, signal),
  })
  const sharedAgents = useQuery({
    queryKey: [...workspaceKeys.space(spaceId), 'agents'],
    queryFn: ({ signal }) => listChatSpaceAgents(spaceId, signal),
  })
  const ownAgents = useQuery({ queryKey: ['catalog-agents', userId], queryFn: () => agentService.listAgents() })
  const onlineEnvironments = useMemo(() => (environments.data ?? []).filter(environment => environment.online), [environments.data])
  const ownAgentIds = useMemo(() => new Set((ownAgents.data ?? []).filter(agent => !agent.archived).map(agent => agent.id)), [ownAgents.data])
  const agents = useMemo(() => {
    const result = new Map<string, string>()
    for (const agent of ownAgents.data ?? []) {
      if (!agent.archived) result.set(agent.id, agent.name)
    }
    for (const agent of sharedAgents.data ?? []) result.set(agent.id, agent.name)
    return result
  }, [ownAgents.data, sharedAgents.data])

  const [title, setTitle] = useState('')
  const [environmentId, setEnvironmentId] = useState('')
  const [agentId, setAgentId] = useState('')
  const [cwd, setCwd] = useState('/')
  const [firstMessage, setFirstMessage] = useState('')
  const [attachments, setAttachments] = useState<SessionAttachment[]>([])
  const [pending, setPending] = useState(false)
  const [error, setError] = useState('')
  const [frozen, setFrozen] = useState<{ body: ChatSpaceSessionCreateDTO; key: string }>()

  useEffect(() => {
    if (!environmentId && onlineEnvironments[0]) setEnvironmentId(onlineEnvironments[0].id)
  }, [environmentId, onlineEnvironments])
  useEffect(() => {
    if (!agentId && agents.size > 0) setAgentId(agents.keys().next().value ?? '')
  }, [agentId, agents])
  useEffect(() => () => {
    for (const controller of uploadControllers.current.values()) controller.abort()
    uploadControllers.current.clear()
  }, [])

  function updateAttachment(operationId: string, update: Partial<SessionAttachment>) {
    setAttachments(current => current.map(item => item.operationId === operationId ? { ...item, ...update } : item))
  }

  async function uploadAttachment(item: SessionAttachment, reconcile: boolean) {
    if (uploadControllers.current.has(item.operationId)) return
    const controller = new AbortController()
    uploadControllers.current.set(item.operationId, controller)
    updateAttachment(item.operationId, { status: 'uploading', progress: 0, error: undefined })
    try {
      const upload = bindTempAttachmentUpload(events, {
        chatSpaceId: spaceId,
        environmentId: item.environmentId,
        cwd: item.cwd,
        createKey: creationKey.current!,
      })
      const receiptId = await upload(item.operationId, item.file, progress => {
        if (!controller.signal.aborted) updateAttachment(item.operationId, { progress })
      }, controller.signal, reconcile)
      if (!controller.signal.aborted) updateAttachment(item.operationId, { status: 'ready', progress: 1, receiptId })
    } catch (failure) {
      if (!controller.signal.aborted) updateAttachment(item.operationId, {
        status: 'failed', error: failure instanceof TempFileError ? failure.status : t('shared.requestFailed'),
      })
    } finally {
      uploadControllers.current.delete(item.operationId)
    }
  }

  function addAttachments(files: File[]) {
    const selected = files.map(file => ({
      operationId: createUuid(), file, environmentId, cwd: cwd.trim(), status: 'uploading' as const, progress: 0,
    }))
    setAttachments(current => [...current, ...selected])
    for (const item of selected) void uploadAttachment(item, false)
  }

  function removeAttachment(operationId: string) {
    uploadControllers.current.get(operationId)?.abort()
    uploadControllers.current.delete(operationId)
    setAttachments(current => current.filter(item => item.operationId !== operationId))
  }

  const unavailable = environments.isError || sharedAgents.isError || ownAgents.isError
  const loading = environments.isPending || sharedAgents.isPending || ownAgents.isPending
  const disabled = pending || Boolean(frozen) || loading || unavailable
  const placementDisabled = disabled || attachments.length > 0
  const attachmentsReady = attachments.every(item => item.status === 'ready' && item.receiptId)
  const submitDisabled = pending || (!frozen && (loading || unavailable || !attachmentsReady))

  async function submit() {
    if (pending || (!frozen && (loading || unavailable || !attachmentsReady))) return
    if (!frozen && !title.trim()) { setError(t('controls.nameRequired')); return }
    if (!frozen && (!environmentId || !onlineEnvironments.some(environment => environment.id === environmentId))) {
      setError(t('workspace.scheduleChooseEnvironment'))
      return
    }
    if (!frozen && (!agentId || !agents.has(agentId))) {
      setError(t('workspace.scheduleChooseAgent'))
      return
    }
    if (!frozen && !isAbsoluteSessionCwd(cwd.trim())) {
      setError(t('workspace.sessionAbsoluteCwd'))
      return
    }
    const body: ChatSpaceSessionCreateDTO = frozen?.body ?? {
      title: title.trim(),
      ...(groupId ? { groupId } : {}),
      environmentId,
      cwd: cwd.trim(),
      agentId,
      ...(firstMessage.trim() || attachments.length > 0 ? { contents: [
        ...(firstMessage.trim() ? [{ type: 'TEXT' as const, text: firstMessage.trim() }] : []),
        ...attachments.map(item => ({ type: 'TEMP_ATTACHMENT' as const, receiptId: item.receiptId! })),
      ] } : {}),
    }
    const key = frozen?.key ?? creationKey.current!
    setPending(true)
    setError('')
    try {
      await onCreate(body, key)
    } catch (failure) {
      if (failure instanceof ApiError && failure.status != null && failure.status >= 400 && failure.status < 500) {
        setFrozen(undefined)
        setError(failure.reason === 'ENVIRONMENT_OFFLINE' ? t('workspace.sessionNoEnvironment')
          : failure.reason === 'CWD_PROBE_FAILED' ? t('workspace.sessionProbeFailed')
            : failure.detail ?? t('shared.requestFailed'))
      } else {
        setFrozen({ body, key })
        setError(t('workspace.createOutcomeUnknown'))
      }
    } finally {
      setPending(false)
    }
  }

  const environmentOptions = onlineEnvironments.map(environment => ({
    value: environment.id,
    label: `${environment.name} (${t(environment.ownerId === userId ? 'workspace.owned' : 'workspace.shared')})`,
  }))
  const agentOptions = [...agents].map(([id, name]) => ({
    value: id,
    label: `${name} (${t(ownAgentIds.has(id) ? 'workspace.owned' : 'workspace.shared')})`,
  }))

  return <Dialog title={t('workspace.scheduleNewSession')} className="modal-touch-target" onClose={onCancel} pending={pending}>
    <form className="modal-body workspace-space-fields" onSubmit={event => { event.preventDefault(); void submit() }}>
      <label htmlFor={`${errorId}-title`}>{t('workspace.scheduleTitle')}</label>
      <TextInput id={`${errorId}-title`} autoFocus value={title} readOnly={disabled}
        onChange={event => setTitle(event.target.value)} />
      <label htmlFor={`${errorId}-agent`}>{t('workspace.scheduleAgent')}</label>
      <Select id={`${errorId}-agent`} aria-label={t('workspace.scheduleAgent')} value={agentId} options={agentOptions}
        placeholder={loading ? t('workspace.loading') : t('workspace.scheduleChooseAgent')} disabled={disabled} onChange={setAgentId} />
      <label htmlFor={`${errorId}-environment`}>{t('workspace.scheduleEnvironment')}</label>
      <Select id={`${errorId}-environment`} aria-label={t('workspace.scheduleEnvironment')} value={environmentId} options={environmentOptions}
        placeholder={loading ? t('workspace.loading') : t('workspace.scheduleChooseEnvironment')} disabled={placementDisabled} onChange={setEnvironmentId} />
      <label htmlFor={`${errorId}-cwd`}>{t('workspace.scheduleCwd')}</label>
      <TextInput id={`${errorId}-cwd`} value={cwd} readOnly={placementDisabled} placeholder="/path/to/project"
        onChange={event => setCwd(event.target.value)} />
      <label htmlFor={`${errorId}-message`}>{t('workspace.sessionFirstMessage')}</label>
      <TextInput id={`${errorId}-message`} value={firstMessage} readOnly={disabled}
        onChange={event => setFirstMessage(event.target.value)} />
      <label htmlFor={`${errorId}-attachments`}>{t('workspace.sessionAttachments')}</label>
      <input id={`${errorId}-attachments`} aria-label={t('workspace.sessionAttachments')} type="file" multiple
        disabled={disabled || !environmentId || !isAbsoluteSessionCwd(cwd.trim())}
        onChange={event => {
          const files = Array.from(event.currentTarget.files ?? [])
          event.currentTarget.value = ''
          if (files.length > 0) addAttachments(files)
        }} />
      {attachments.map(item => <div key={item.operationId} className="workspace-space-hint">
        <span>{item.file.name} {item.status === 'uploading' ? `${Math.round(item.progress * 100)}%` : ''}</span>
        {item.status === 'failed' && <><span role="status">{item.error}</span>
          <Button type="button" variant="secondary" disabled={disabled} onClick={() => void uploadAttachment(item, true)}>{t('ai.runtime.composer.retryUpload', { name: item.file.name })}</Button></>}
        {item.status === 'ready' && <span role="status">{t('workspace.sessionUploadReady')}</span>}
        {item.status === 'uploading' && <progress aria-label={t('ai.runtime.composer.uploading')} value={item.progress} max={1} />}
        <Button type="button" variant="secondary" disabled={disabled}
          aria-label={t('workspace.sessionRemoveAttachment', { name: item.file.name })}
          onClick={() => removeAttachment(item.operationId)}>{t('shared.cancel')}</Button>
      </div>)}
      {loading && <p className="workspace-space-hint">{t('workspace.loading')}</p>}
      {unavailable && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
      {onlineEnvironments.length === 0 && environments.isSuccess && <FieldError role="alert">{t('workspace.sessionNoEnvironment')}</FieldError>}
      {agents.size === 0 && ownAgents.isSuccess && sharedAgents.isSuccess && <FieldError role="alert">{t('workspace.sessionNoAgent')}</FieldError>}
      {error && <FieldError role="alert" id={`${errorId}-error`}>{error}</FieldError>}
      <div className="ui-name-dialog-actions">
        <Button variant="secondary" onClick={onCancel} disabled={pending}>{t('shared.cancel')}</Button>
        <Button type="submit" loading={pending} disabled={submitDisabled}>{frozen ? t('workspace.retryCreation') : t('workspace.createSession')}</Button>
      </div>
    </form>
  </Dialog>
}
