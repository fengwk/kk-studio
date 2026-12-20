import { useId, useState } from 'react'
import { MessageSquarePlus } from 'lucide-react'
import { createUuid } from '@/shared/lib/uuid'
import { ApiError } from '@/shared/api/client'
import type { ChatSpaceSessionCreateDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { PlacementField } from './PlacementField'
import { HostDirectoryField } from './HostDirectoryField'
import { useSpacePlacementOptions } from './useSpacePlacementOptions'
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
  const [creationKey] = useState(createUuid)
  const placement = useSpacePlacementOptions(spaceId, userId)
  const { agents, environments, pending: loading, failed: unavailable } = placement
  const [title, setTitle] = useState('')
  const [selectedEnvironment, setSelectedEnvironment] = useState<string>()
  const [selectedAgent, setSelectedAgent] = useState<string>()
  const [cwd, setCwd] = useState('')
  const [pending, setPending] = useState(false)
  const [error, setError] = useState('')
  const [frozen, setFrozen] = useState<ChatSpaceSessionCreateDTO>()

  // Only an untouched field follows the first option. A missing selection must not switch targets.
  const agentId = selectedAgent ?? agents.options[0]?.value ?? ''
  const boundEnvironmentId = agentId ? agents.environmentByAgent?.get(agentId) ?? null : null
  const environmentId = boundEnvironmentId ?? selectedEnvironment ?? environments.options[0]?.value ?? ''

  const availableEnv = environments.options.some(option => option.value === environmentId)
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
  const editable = !pending && !frozen
  const canCreate = !loading && !unavailable && !boundEnvironmentUnavailable && !!title.trim() && availableEnv && !!cwd && agents.options.some(item => item.value === agentId)

  function changeAgent(next: string) {
    const nextBound = agents.environmentByAgent?.get(next) ?? null
    const nextEnvironment = nextBound ?? environmentId
    if (nextEnvironment !== environmentId) {
      setCwd('')
    }
    setSelectedAgent(next)
    setSelectedEnvironment(nextEnvironment)
  }

  async function submit() {
    if (pending || (!frozen && !canCreate)) return
    const body = frozen ?? { title: title.trim(), ...(groupId ? { groupId } : {}), environmentId, cwd, agentId }
    setPending(true)
    setError('')
    try {
      await onCreate(body, creationKey)
    } catch (failure) {
      if (failure instanceof ApiError && failure.status != null && failure.status >= 400 && failure.status < 500) {
        setFrozen(undefined)
        setError(failure.reason === 'ENVIRONMENT_OFFLINE' ? t('chatSpace.sessionNoEnvironment')
          : failure.reason === 'CWD_PROBE_FAILED' ? t('chatSpace.sessionProbeFailed') : failure.detail ?? t('shared.requestFailed'))
      } else {
        setFrozen(body)
        setError(t('chatSpace.createOutcomeUnknown'))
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
          <PlacementField kind="agent" choices={agents} value={agentId} disabled={!editable} onChange={changeAgent} />
          <PlacementField kind="environment" choices={environmentChoices} value={environmentId} disabled={!editable || boundEnvironmentId != null}
            onChange={next => { setSelectedEnvironment(next); if (next !== environmentId) setCwd('') }} />
          <div className="session-create-field session-create-wide">
            <FieldLabel htmlFor={id + '-cwd'} required>{t('chatSpace.scheduleCwd')}</FieldLabel>
            <HostDirectoryField key={environmentId} id={id + '-cwd'} label={t('chatSpace.scheduleCwd')} spaceId={spaceId}
              environmentId={availableEnv ? environmentId : undefined} value={cwd} disabled={!editable || unavailable}
              onChange={next => {
                // Editing a host path confirms its host, even when the host was auto-selected.
                setSelectedEnvironment(environmentId)
                setCwd(next)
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
