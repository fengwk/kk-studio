import { useId, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { MessageSquarePlus } from 'lucide-react'
import { createUuid } from '@/shared/lib/uuid'
import { ApiError, isDefiniteWriteFailure } from '@/shared/api/client'
import type { ChatSpaceSessionCreateDTO, WorkspaceMode } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { PlacementField } from './PlacementField'
import { WorkspaceDirectoryFields } from './WorkspaceDirectoryFields'
import { useSpacePlacementOptions } from './useSpacePlacementOptions'
import { workspaceCapabilityQuery } from './queries'
import { isAbsoluteSessionCwd } from './session-creation'
import './session-create.css'

/** Create the placement only. The thread composer owns all user messages and uploads. */
export function SessionCreationDialog({ spaceId, userId, groupId, onCreate, onCancel }: {
  spaceId: string
  userId: string
  groupId?: string
  onCreate: (body: ChatSpaceSessionCreateDTO, idempotencyKey: string) => Promise<void>
  onCancel: () => void
}) {
  const { t } = useI18n()
  const id = useId()
  const placement = useSpacePlacementOptions(spaceId, userId)
  const { agents, environments, pending: loading, failed: unavailable } = placement
  const [title, setTitle] = useState('')
  const [selection, setSelection] = useState<{
    agentId: string; environmentId: string; boundEnvironmentId: string | null
  }>()
  const [stale, setStale] = useState<'agent' | 'environment'>()
  const [directoryRevision, setDirectoryRevision] = useState(0)
  const [cwd, setCwd] = useState('')
  const [workspaceMode, setWorkspaceMode] = useState<WorkspaceMode>('MANAGED')
  const [pending, setPending] = useState(false)
  const [rejection, setRejection] = useState<Pick<ApiError, 'reason' | 'detail'>>()
  const [frozen, setFrozen] = useState<{ body: ChatSpaceSessionCreateDTO; key: string }>()

  const agentId = selection?.agentId ?? agents.options[0]?.value ?? ''
  const currentBinding = agents.environmentByAgent?.get(agentId) ?? null
  const boundEnvironmentId = selection ? selection.boundEnvironmentId : currentBinding
  const environmentId = selection?.environmentId ?? boundEnvironmentId ?? environments.options[0]?.value ?? ''
  const availableAgent = agents.options.some(option => option.value === agentId && !option.disabled)
  const availableEnv = environments.options.some(option => option.value === environmentId && !option.disabled)
  // Remember invalidation even if the next refresh restores the same IDs.
  if (selection && stale !== 'agent') {
    if (!availableAgent || boundEnvironmentId !== currentBinding || (boundEnvironmentId && !availableEnv)) {
      setStale('agent')
    } else if (!availableEnv && !stale) {
      setStale('environment')
    }
  }
  const boundEnvironmentUnavailable = boundEnvironmentId != null && !availableEnv
  const boundEnvironmentName = boundEnvironmentId
    ? environments.labels?.get(boundEnvironmentId) ?? boundEnvironmentId
    : ''
  const environmentChoices = boundEnvironmentUnavailable && boundEnvironmentId
    ? {
        ...environments,
        options: [...environments.options, {
          value: boundEnvironmentId,
          label: `${boundEnvironmentName} · ${t('ai.catalog.form.environmentUnavailable')}`,
          disabled: true,
        }],
      }
    : environments
  const capability = useQuery(workspaceCapabilityQuery(spaceId, availableEnv ? environmentId : ''))
  const directoryReady = workspaceMode === 'MANAGED'
    ? capability.data?.available === true
    : isAbsoluteSessionCwd(cwd)
  function errorText() {
    if (pending) return null
    if (frozen) return t('chatSpace.createOutcomeUnknown')
    if (!rejection) return null
    if (rejection.reason === 'ENVIRONMENT_OFFLINE') return t('chatSpace.sessionNoEnvironment')
    if (rejection.reason === 'CWD_PROBE_FAILED') return t('chatSpace.sessionProbeFailed')
    return rejection.detail ?? t('shared.requestFailed')
  }
  const error = errorText()
  const editable = !pending && !frozen
  const canCreate = !loading && !unavailable && !stale && availableAgent && availableEnv && !!title.trim() && directoryReady

  function select(nextAgent: string, nextEnvironment: string) {
    const binding = agents.environmentByAgent?.get(nextAgent) ?? null
    const host = binding ?? nextEnvironment
    if (stale || host !== environmentId) {
      setDirectoryRevision(value => value + 1)
      setCwd('')
    }
    setStale(undefined)
    setSelection({ agentId: nextAgent, environmentId: host, boundEnvironmentId: binding })
  }

  async function submit() {
    if (pending || (!frozen && !canCreate)) return
    const attempt = frozen ?? {
      body: {
        title: title.trim(),
        ...(groupId ? { groupId } : {}),
        environmentId,
        workspaceMode,
        ...(workspaceMode === 'EXISTING' ? { cwd } : {}),
        agentId,
      },
      key: createUuid(),
    }
    setPending(true)
    setRejection(undefined)
    try {
      await onCreate(attempt.body, attempt.key)
    } catch (failure) {
      if (isDefiniteWriteFailure(failure, !!frozen)) {
        setFrozen(undefined)
        setRejection(failure instanceof ApiError ? failure : {})
      } else {
        setFrozen(attempt)
      }
    } finally { setPending(false) }
  }
  return <Dialog title={t('chatSpace.scheduleNewSession')} headerIcon={<MessageSquarePlus aria-hidden="true" />}
    className="session-create-dialog modal-touch-target" onClose={onCancel} pending={pending} initialFocusSelector="input">
    <form className="modal-card-form" onSubmit={event => { event.preventDefault(); void submit() }}>
      <div className="modal-body">
        <div className="session-create-fields">
          <div className="session-create-field session-create-wide">
            <FieldLabel htmlFor={id + '-title'} required>{t('chatSpace.scheduleTitle')}</FieldLabel>
            <TextInput id={id + '-title'} value={title} required readOnly={!editable} onChange={event => setTitle(event.target.value)} />
          </div>
          <PlacementField kind="agent" choices={agents} value={editable && stale === 'agent' ? '' : agentId}
            disabled={!editable} onChange={next => select(next, environmentId)} />
          <PlacementField kind="environment" choices={environmentChoices} value={editable && stale ? '' : environmentId}
            disabled={!editable || stale === 'agent' || boundEnvironmentId != null || !availableAgent}
            onChange={next => select(agentId, next)} />
          <div className="session-create-wide">
            <WorkspaceDirectoryFields spaceId={spaceId} environmentId={environmentId}
              directoryEnvironmentId={availableEnv && !unavailable && availableAgent && !stale ? environmentId : ''}
              resetKey={directoryRevision}
              workspaceMode={workspaceMode} cwd={cwd} disabled={!editable || unavailable || !availableAgent || !!stale}
              onChange={next => {
                setSelection({ agentId, environmentId, boundEnvironmentId })
                setWorkspaceMode(next.workspaceMode)
                setCwd(next.cwd)
              }} />
          </div>
        </div>
        {boundEnvironmentUnavailable && <FieldError role="status">{t('chatSpace.agentEnvironmentUnavailable', { name: boundEnvironmentName })}</FieldError>}
        {loading && <LoadingIndicator label={t('ai.common.loadingResources')} />}
        {unavailable && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
        {error && <FieldError role="alert">{error}</FieldError>}
      </div>
      <div className="modal-footer">
        <Button variant="secondary" onClick={onCancel} disabled={pending}>{t('shared.cancel')}</Button>
        <Button type="submit" loading={pending} disabled={pending || (!frozen && !canCreate)}>{t(frozen ? 'chatSpace.retryCreation' : 'chatSpace.createSession')}</Button>
      </div>
    </form>
  </Dialog>
}
