import { useEffect, useId, type ReactNode } from 'react'
import { CalendarClock } from 'lucide-react'
import type { ScheduleDraftDTO as Draft, ScheduleTargetDTO as Target, ScheduleTriggerDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextArea } from '@/shared/ui/controls/TextArea'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { PlacementField } from './PlacementField'
import type { PlacementAgentChoices, PlacementChoices } from './useSpacePlacementOptions'
import { WorkspaceDirectoryFields } from './HostDirectoryField'
import { repeatTrigger, weekdays } from './schedule-trigger'

const today = () => {
  const date = new Date()
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, '0')}-${String(date.getDate()).padStart(2, '0')}`
}

/** Associate the visible label with the native input or Select trigger in either layout. */
function ScheduleField({ label, wide, required, children }: { label: string; wide?: boolean; required?: boolean; children: (id: string) => ReactNode }) {
  const id = useId()
  return <div className="space-schedule-field" data-wide={wide || undefined}>
    <FieldLabel required={required} htmlFor={id}>{label}</FieldLabel>
    {children(id)}
  </div>
}

export function ScheduleEditor({ spaces, spaceId, draft, edit, loading, unavailable, agents, environments, threads, folders, threadEnvironments, onChange, onSave, onCancel, busy, retryOnly, error }: {
  spaces: { value: string; label: string }[]; spaceId: string; draft: Draft; edit: boolean; loading: boolean; unavailable: boolean; agents: PlacementAgentChoices
  environments: PlacementChoices; threads: { value: string; label: string }[]; folders: { value: string; label: string }[]; threadEnvironments?: ReadonlyMap<string, string>; onChange: (patch: Partial<Draft>) => void; onSave: () => void; onCancel: () => void; busy: boolean; retryOnly?: boolean; error: string
}) {
  const { t } = useI18n()
  const locked = retryOnly || busy
  const target = draft.target
  const trigger = draft.trigger
  const boundEnvironmentId = draft.agentId ? agents.environmentByAgent?.get(draft.agentId) ?? null : null
  const boundEnvironmentName = boundEnvironmentId
    ? environments.labels?.get(boundEnvironmentId) ?? boundEnvironmentId
    : ''
  const targetEnvironmentId = target.type === 'NEW_SESSION'
    ? boundEnvironmentId ?? target.environmentId ?? ''
    : ''
  const boundEnvironmentUnavailable = target.type === 'NEW_SESSION'
    && boundEnvironmentId != null
    && !environments.options.some(option => option.value === boundEnvironmentId)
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
  const targetThreadEnvironment = target.type !== 'NEW_SESSION' && target.threadId
    ? threadEnvironments?.get(target.threadId)
    : undefined
  const agentChoices: PlacementAgentChoices = targetThreadEnvironment
    ? {
        ...agents,
        options: agents.options.map((option) => {
          const bound = agents.environmentByAgent?.get(option.value)
          return bound && bound !== targetThreadEnvironment ? { ...option, disabled: true } : option
        }),
      }
    : agents
  const triggerChange = (next: ScheduleTriggerDTO) => onChange({ trigger: next })

  useEffect(() => {
    if (boundEnvironmentId && target.type === 'NEW_SESSION' && target.environmentId !== boundEnvironmentId) {
      onChange({ target: { ...target, environmentId: boundEnvironmentId, cwd: '' } })
    }
  }, [boundEnvironmentId, onChange, target])
  return <Dialog headerIcon={<CalendarClock aria-hidden="true" />} title={t(edit ? 'space.scheduleEdit' : 'space.scheduleCreate')} className="space-schedule-editor modal-touch-target"
    onClose={onCancel} pending={busy} initialFocusSelector="input">
    <form className="modal-card-form" noValidate onSubmit={event => { event.preventDefault(); onSave() }}>
      <div className="modal-body">
        <div className="space-schedule-fields">
          <ScheduleField required label={t('space.scheduleTitle')} wide>{id =>
            <TextInput required maxLength={256} disabled={locked} id={id} value={draft.title} onChange={event => onChange({ title: event.target.value })} />
          }</ScheduleField>
          <ScheduleField required label={t('space.scheduleMessage')} wide>{id =>
            <TextArea required disabled={locked} id={id} rows={2} value={draft.message} onChange={event => onChange({ message: event.target.value })} />
          }</ScheduleField>
          <ScheduleField required label={t('space.scheduleSpace')} wide>{id =>
            <Select required disabled={locked} id={id} value={spaceId} options={spaces}
              onChange={value => {
                if (value !== spaceId) onChange({ target: { type: target.type, spaceId: value, workspaceMode: target.workspaceMode, environmentId: target.environmentId } })
              }} />
          }</ScheduleField>
          <PlacementField kind="agent" choices={agentChoices} value={draft.agentId} disabled={locked}
            onChange={agentId => {
              if (agentId === draft.agentId) return
              const nextBound = agents.environmentByAgent?.get(agentId) ?? null
              if (target.type === 'NEW_SESSION' && nextBound && nextBound !== (target.environmentId ?? '')) {
                onChange({ agentId, target: { ...target, environmentId: nextBound, cwd: '' } })
              } else {
                onChange({ agentId })
              }
            }} />
          <ScheduleField required label={t('space.scheduleTarget')}>{id =>
            <Select required disabled={locked} id={id} value={target.type} options={[
              { value: 'NEW_SESSION', label: t('space.scheduleNewSession') }, { value: 'CONTINUE', label: t('space.scheduleContinue') },
              { value: 'BRANCH', label: t('space.scheduleBranch') },
            ]} onChange={value => {
              const type = value as Target['type']
              onChange({
                target: type === 'NEW_SESSION'
                  ? { type, spaceId, environmentId: boundEnvironmentId ?? environments.options[0]?.value ?? '', workspaceMode: 'MANAGED' }
                  : { type, spaceId },
              })
            }} />
          }</ScheduleField>
          {target.type === 'NEW_SESSION' ? <>
            <PlacementField kind="environment" choices={environmentChoices} value={targetEnvironmentId} disabled={locked || boundEnvironmentId != null}
              onChange={environmentId => {
                if (environmentId !== target.environmentId) onChange({ target: { ...target, environmentId, cwd: '' } })
              }} />
            <ScheduleField label={t('space.scheduleFolder')}>{id =>
              <Select disabled={locked || !spaceId} id={id} value={target.folderId ?? ''} options={spaceId ? [{ value: '', label: t('space.scheduleRoot') }, ...folders] : []}
                onChange={folderId => onChange({ target: { ...target, folderId: folderId || undefined } })} />
            }</ScheduleField>
            <div className="space-schedule-field" data-wide>
              <WorkspaceDirectoryFields spaceId={spaceId} environmentId={spaceId && environments.options.some(option => option.value === targetEnvironmentId) ? targetEnvironmentId : ''}
                workspaceMode={target.workspaceMode ?? undefined} cwd={target.cwd ?? ''}
                disabled={locked || unavailable || loading}
                onChange={next => onChange({
                  target: next.workspaceMode === 'MANAGED'
                    ? { type: 'NEW_SESSION', spaceId, environmentId: target.environmentId, workspaceMode: 'MANAGED', ...(target.folderId ? { folderId: target.folderId } : {}) }
                    : { ...target, workspaceMode: 'EXISTING', cwd: next.cwd },
                })} />
            </div>
          </> : <>
            <ScheduleField required label={t('space.scheduleThread')} wide>{id =>
              <Select required disabled={locked} id={id} value={target.threadId ?? ''} options={threads} placeholder={t('space.scheduleThreadHint')} onChange={threadId => onChange({ target: { ...target, threadId } })} />
            }</ScheduleField>
            <p className="space-schedule-note">{t('space.scheduleContinueHelp')}</p>
          </>}
        </div>
        <div className="space-schedule-fields">
          <ScheduleField required label={t('space.scheduleTrigger')} wide={trigger.type === 'ONCE'}>{id =>
            <Select required disabled={locked} id={id} value={trigger.type} options={[{ value: 'REPEAT', label: t('space.scheduleRepeating') }, { value: 'ONCE', label: t('space.scheduleOnce') }]}
              onChange={value => triggerChange(value === 'ONCE' ? { type: 'ONCE', localDate: today(), time: '09:00', catchUpMinutes: trigger.catchUpMinutes ?? 10 } : repeatTrigger('DAILY', trigger.catchUpMinutes ?? 10))} />
          }</ScheduleField>
          {trigger.type === 'ONCE' ? <ScheduleField required label={t('space.scheduleDate')}>{id =>
            <TextInput required disabled={locked} id={id} type="date" value={trigger.localDate ?? ''} onChange={event => triggerChange({ ...trigger, localDate: event.target.value })} />
          }</ScheduleField> : <ScheduleField required label={t('space.scheduleFrequency')}>{id =>
            <Select required disabled={locked} id={id} value={trigger.frequency ?? 'DAILY'} options={[
              { value: 'DAILY', label: t('space.scheduleDaily') }, { value: 'WEEKDAYS', label: t('space.scheduleWeekdays') },
              { value: 'WEEKLY', label: t('space.scheduleWeekly') }, { value: 'HOURLY', label: t('space.scheduleHourly') },
              { value: 'CRON', label: t('space.scheduleCron') },
            ]} onChange={value => triggerChange(repeatTrigger(value as NonNullable<ScheduleTriggerDTO['frequency']>, trigger.catchUpMinutes ?? 10))} />
          }</ScheduleField>}
          {(trigger.type === 'ONCE' || trigger.frequency === 'DAILY' || trigger.frequency === 'WEEKDAYS' || trigger.frequency === 'WEEKLY') &&
            <ScheduleField required label={t('space.scheduleTime')}>{id =>
              <TextInput required disabled={locked} id={id} type="time" value={trigger.time ?? ''} onChange={event => triggerChange({ ...trigger, time: event.target.value })} />
            }</ScheduleField>}
          {trigger.type === 'REPEAT' && trigger.frequency === 'WEEKLY' && <ScheduleField required label={t('space.scheduleWeekday')}>{id =>
            <Select required disabled={locked} id={id} value={trigger.weekday ?? 'MONDAY'} options={weekdays.map(([value, labelKey]) => ({ value, label: t(labelKey) }))}
              onChange={weekday => triggerChange({ ...trigger, weekday })} />
          }</ScheduleField>}
          {trigger.type === 'REPEAT' && trigger.frequency === 'HOURLY' && <ScheduleField required label={t('space.scheduleMinute')}>{id =>
            <TextInput required disabled={locked} id={id} type="number" min={0} max={59} value={trigger.minute ?? 0} onChange={event => triggerChange({ ...trigger, minute: event.target.value === '' ? undefined : Number(event.target.value) })} />
          }</ScheduleField>}
          {trigger.type === 'REPEAT' && trigger.frequency === 'CRON' && <ScheduleField required label={t('space.scheduleCronFive')}>{id =>
            <TextInput required disabled={locked} id={id} value={trigger.cron ?? ''} placeholder={t('space.scheduleCronPlaceholder')} onChange={event => triggerChange({ ...trigger, cron: event.target.value })} />
          }</ScheduleField>}
          <ScheduleField required label={t('space.scheduleTimeZone')}>{id =>
            <TextInput required disabled={locked} id={id} value={draft.timeZone} placeholder={t('space.scheduleTimeZonePlaceholder')} onChange={event => onChange({ timeZone: event.target.value })} />
          }</ScheduleField>
          <ScheduleField label={t('space.scheduleCatchUp')}>{id =>
            <TextInput disabled={locked} id={id} type="number" min={0} max={1440} value={trigger.catchUpMinutes ?? 10} onChange={event => triggerChange({ ...trigger, catchUpMinutes: event.target.value === '' ? undefined : Number(event.target.value) })} />
          }</ScheduleField>
          <p className="space-schedule-note">{t('space.scheduleMissedRuns', { minutes: trigger.catchUpMinutes ?? 10 })}</p>
        </div>
        {boundEnvironmentUnavailable && <FieldError role="status">{t('space.agentEnvironmentUnavailable', { name: boundEnvironmentName })}</FieldError>}
        {!retryOnly && loading && <LoadingIndicator label={t('space.loading')} />}
        {!retryOnly && unavailable && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
        {error && <FieldError role="alert">{error}</FieldError>}
      </div>
      <div className="modal-footer">
        <Button variant="secondary" onClick={onCancel} disabled={busy}>{t('shared.cancel')}</Button>
        <Button type="submit" loading={busy} disabled={busy || (!retryOnly && (!spaceId || loading || unavailable || boundEnvironmentUnavailable))}>{t(retryOnly ? 'space.retryCreation' : edit ? 'space.save' : 'space.scheduleCreate')}</Button>
      </div>
    </form>
  </Dialog>
}
