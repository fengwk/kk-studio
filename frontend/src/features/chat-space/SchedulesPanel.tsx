import { useMemo, useState } from 'react'
import { useInfiniteQuery, useQuery, useQueryClient } from '@tanstack/react-query'
import { createUuid } from '@/shared/lib/uuid'
import { agentService } from '@/shared/api/agent-service'
import { apiErrorDetail, isConflictError, isConflictReason, request } from '@/shared/api/client'
import { apiErrorCategoryKey } from '@/shared/lib/user-facing-error'
import type {
  ChatSpaceMemberDTO, ChatSpaceScheduleDTO, ChatSpaceScheduleDraftDTO, ChatSpaceSchedulePatchDTO,
  ChatSpaceScheduleTargetDTO, ChatSpaceTreeDTO, ScheduleTriggerDTO,
} from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { Select } from '@/shared/ui/controls/Select'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { chatSpaceKeys } from './queries'
import { isAbsoluteSessionCwd } from './session-creation'
import { listChatSpaceAgents, listChatSpaceEnvironments, listChatSpaceMembers } from './chat-space-api'

type Target = ChatSpaceScheduleTargetDTO
type Schedule = ChatSpaceScheduleDTO
type Draft = ChatSpaceScheduleDraftDTO
const scheduleKey = (spaceId: string) => [...chatSpaceKeys.space(spaceId), 'schedules']
const weekdays = [
  ['MONDAY', 'chatSpace.scheduleWeekdayMonday'], ['TUESDAY', 'chatSpace.scheduleWeekdayTuesday'],
  ['WEDNESDAY', 'chatSpace.scheduleWeekdayWednesday'], ['THURSDAY', 'chatSpace.scheduleWeekdayThursday'],
  ['FRIDAY', 'chatSpace.scheduleWeekdayFriday'], ['SATURDAY', 'chatSpace.scheduleWeekdaySaturday'],
  ['SUNDAY', 'chatSpace.scheduleWeekdaySunday'],
] as const
const today = () => {
  const date = new Date()
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, '0')}-${String(date.getDate()).padStart(2, '0')}`
}

function repeatTrigger(frequency: NonNullable<ScheduleTriggerDTO['frequency']>, catchUpMinutes = 10): ScheduleTriggerDTO {
  if (frequency === 'HOURLY') return { type: 'REPEAT', frequency, minute: 0, catchUpMinutes }
  if (frequency === 'CRON') return { type: 'REPEAT', frequency, cron: '0 * * * *', catchUpMinutes }
  return { type: 'REPEAT', frequency, time: '09:00', catchUpMinutes, ...(frequency === 'WEEKLY' ? { weekday: 'MONDAY' } : {}) }
}

export function SchedulesPanel({ spaceId, userId, tree }: { spaceId: string; userId: string; tree: ChatSpaceTreeDTO }) {
  const { t } = useI18n()
  const client = useQueryClient()
  const [open, setOpen] = useState(false)
  const [editing, setEditing] = useState<Schedule>()
  const [draft, setDraft] = useState<Draft>()
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const schedules = useQuery({ queryKey: scheduleKey(spaceId), enabled: open, queryFn: async ({ signal }) =>
    request('GET /api/chat-spaces/{spaceId}/schedules', { path: { spaceId } }, { signal }) })
  const members = useQuery({ queryKey: [...chatSpaceKeys.space(spaceId), 'members'], enabled: open, queryFn: ({ signal }) => listChatSpaceMembers(spaceId, signal) })
  const environments = useQuery({ queryKey: [...chatSpaceKeys.space(spaceId), 'environments'], enabled: Boolean(draft), queryFn: ({ signal }) => listChatSpaceEnvironments(spaceId, signal) })
  const sharedAgents = useQuery({ queryKey: [...chatSpaceKeys.space(spaceId), 'agents'], enabled: Boolean(draft), queryFn: ({ signal }) => listChatSpaceAgents(spaceId, signal) })
  const ownAgents = useQuery({ queryKey: ['catalog-agents', userId], enabled: Boolean(draft), queryFn: () => agentService.listAgents() })
  const onlineEnvironments = useMemo(() => (environments.data ?? []).filter(item => item.online), [environments.data])
  const ownAgentIds = useMemo(() => new Set((ownAgents.data ?? []).filter(item => !item.archived).map(item => item.id)), [ownAgents.data])
  const agents = useMemo(() => {
    const result = new Map<string, string>()
    for (const agent of ownAgents.data ?? []) if (!agent.archived) result.set(agent.id, agent.name)
    for (const agent of sharedAgents.data ?? []) result.set(agent.id, agent.name)
    return result
  }, [ownAgents.data, sharedAgents.data])
  const isSpaceOwner = members.data?.some((member: ChatSpaceMemberDTO) => member.userId === userId && member.role === 'OWNER') ?? false
  const resourcesLoading = environments.isPending || sharedAgents.isPending || ownAgents.isPending || members.isPending
  const resourcesError = environments.isError || sharedAgents.isError || ownAgents.isError || members.isError
  const threads = tree.items.flatMap(item => (item.branches ?? []).map(branch => ({
    value: branch.id, label: `${item.sessionTitle ?? item.cwd ?? t('chatSpace.session')} / ${branch.title}`,
  })))
  const groups = tree.groups.map(group => ({ value: group.id, label: group.name }))
  const change = (patch: Partial<Draft>) => setDraft(current => current ? { ...current, ...patch } : current)
  const beginCreate = () => {
    setEditing(undefined); setError('')
    setDraft({ title: '', message: '', enabled: true, trigger: repeatTrigger('DAILY'), timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC', agentId: '', target: { type: 'NEW_SESSION', environmentId: '', cwd: '/' } })
  }
  const beginEdit = (item: Schedule) => { setEditing(item); setError(''); setDraft({ title: item.title, message: item.message, enabled: item.enabled, trigger: item.trigger, timeZone: item.timeZone, agentId: item.agentId, target: item.target }) }
  async function refresh() { await client.invalidateQueries({ queryKey: scheduleKey(spaceId) }) }
  async function showRequestError(failure: unknown, isEditing = false) {
    if (isConflictError(failure)) {
      const staleMessageKey = isEditing ? 'chatSpace.scheduleStaleEdit' : 'chatSpace.scheduleStaleVersion'
      setError(t(isConflictReason(failure, 'STALE_VERSION') ? staleMessageKey : 'chatSpace.scheduleConflict'))
      await refresh()
      return
    }
    const categoryKey = apiErrorCategoryKey(failure)
    setError(categoryKey ? t(categoryKey) : apiErrorDetail(failure) ?? t('shared.requestFailed'))
  }
  async function save() {
    if (!draft || busy || resourcesLoading || resourcesError) return
    const value = { ...draft, title: draft.title.trim(), message: draft.message.trim(), timeZone: draft.timeZone.trim(), trigger: { ...draft.trigger, catchUpMinutes: draft.trigger.catchUpMinutes ?? 10 } }
    if (!value.title || !value.message || !value.agentId || !value.timeZone) { setError(t('chatSpace.scheduleRequired')); return }
    try { new Intl.DateTimeFormat('en', { timeZone: value.timeZone }) } catch { setError(t('chatSpace.scheduleEnterTimeZone')); return }
    const trigger = value.trigger
    if (trigger.catchUpMinutes < 0 || trigger.catchUpMinutes > 1440) { setError(t('chatSpace.scheduleCatchUpRange')); return }
    if (trigger.type === 'ONCE' && (!trigger.localDate || !trigger.time)) { setError(t('chatSpace.scheduleChooseDateTime')); return }
    if (trigger.type === 'REPEAT' && trigger.frequency === 'WEEKLY' && !trigger.weekday) { setError(t('chatSpace.scheduleChooseWeekday')); return }
    if (trigger.type === 'REPEAT' && trigger.frequency === 'CRON' && !trigger.cron?.trim()) { setError(t('chatSpace.scheduleEnterCron')); return }
    if (trigger.type === 'REPEAT' && trigger.frequency === 'HOURLY' && (trigger.minute == null || trigger.minute < 0 || trigger.minute > 59)) { setError(t('chatSpace.scheduleMinuteRange')); return }
    if (value.target.type === 'NEW_SESSION' && (!value.target.environmentId || !isAbsoluteSessionCwd(value.target.cwd?.trim() ?? ''))) { setError(t('chatSpace.scheduleTargetRequired')); return }
    if (value.target.type !== 'NEW_SESSION' && !threads.some(thread => thread.value === value.target.threadId)) { setError(t('chatSpace.scheduleThreadRequired')); return }
    setBusy(true); setError('')
    try {
      if (editing) {
        const body: ChatSpaceSchedulePatchDTO = { expectedVersion: editing.version, ...value }
        await request('PATCH /api/chat-spaces/{spaceId}/schedules/{id}', { path: { spaceId, id: editing.id }, body })
      } else {
        await request('POST /api/chat-spaces/{spaceId}/schedules', { path: { spaceId }, body: value }, { idempotencyKey: createUuid() })
      }
      await refresh(); setDraft(undefined)
    } catch (failure) { await showRequestError(failure, editing != null) } finally { setBusy(false) }
  }
  async function toggle(item: Schedule) {
    setBusy(true); setError('')
    try {
      await request('PATCH /api/chat-spaces/{spaceId}/schedules/{id}', { path: { spaceId, id: item.id }, body: { expectedVersion: item.version, enabled: !item.enabled } })
      await refresh()
    } catch (failure) { await showRequestError(failure) } finally { setBusy(false) }
  }
  async function remove(item: Schedule) {
    setBusy(true); setError('')
    try {
      await request('DELETE /api/chat-spaces/{spaceId}/schedules/{id}', { path: { spaceId, id: item.id }, query: { expectedVersion: item.version } })
      await refresh()
    } catch (failure) { await showRequestError(failure) } finally { setBusy(false) }
  }
  async function run(item: Schedule) {
    setBusy(true); setError('')
    try {
      await request('POST /api/chat-spaces/{spaceId}/schedules/{id}/runs', { path: { spaceId, id: item.id } }, { idempotencyKey: createUuid() })
      await client.invalidateQueries({ queryKey: [...scheduleKey(spaceId), item.id, 'runs'] })
    } catch (failure) { await showRequestError(failure) } finally { setBusy(false) }
  }

  return <section className="chat-space-schedules">
    <Button variant="secondary" size="compact" onClick={() => { setOpen(true); setError('') }}>{t('chatSpace.schedules')}</Button>
    {open && <Dialog title={t('chatSpace.schedules')} className="modal-touch-target" onClose={() => { if (!busy) { setOpen(false); setDraft(undefined) } }} pending={busy}>
      <div className="modal-body chat-space-space-fields">
        <Button onClick={beginCreate}>{t('chatSpace.scheduleCreate')}</Button>
        {schedules.isPending && <p>{t('chatSpace.loading')}</p>}
        {schedules.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
        {members.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
        {schedules.data?.length === 0 && <p>{t('chatSpace.scheduleEmpty')}</p>}
        {schedules.data?.map(item => <ScheduleRow key={item.id} item={item} isCreator={item.ownerUserId === userId} isSpaceOwner={isSpaceOwner} busy={busy}
          onEdit={() => beginEdit(item)} onToggle={() => void toggle(item)} onDelete={() => void remove(item)} onRun={() => void run(item)} spaceId={spaceId} />)}
        {error && !draft && <FieldError role="alert">{error}</FieldError>}
      </div>
      {draft && <ScheduleEditor draft={draft} edit={Boolean(editing)} loading={resourcesLoading} unavailable={resourcesError}
        agents={agents} ownAgentIds={ownAgentIds} environments={onlineEnvironments.map(item => ({ id: item.id, name: item.name, own: item.ownerId === userId }))}
        threads={threads} groups={groups} onChange={change} onSave={() => void save()} onCancel={() => { setDraft(undefined); setError('') }} busy={busy} error={error} />}
    </Dialog>}
  </section>
}

function ScheduleEditor({ draft, edit, loading, unavailable, agents, ownAgentIds, environments, threads, groups, onChange, onSave, onCancel, busy, error }: {
  draft: Draft; edit: boolean; loading: boolean; unavailable: boolean; agents: Map<string, string>; ownAgentIds: Set<string>
  environments: { id: string; name: string; own: boolean }[]; threads: { value: string; label: string }[]; groups: { value: string; label: string }[]; onChange: (patch: Partial<Draft>) => void; onSave: () => void; onCancel: () => void; busy: boolean; error: string
}) {
  const { t } = useI18n()
  const target = draft.target
  const trigger = draft.trigger
  const triggerChange = (next: ScheduleTriggerDTO) => onChange({ trigger: next })
  return <form className="chat-space-space-fields" onSubmit={event => { event.preventDefault(); onSave() }}>
    <label>{t('chatSpace.scheduleTitle')}</label><TextInput aria-label={t('chatSpace.scheduleTitle')} value={draft.title} onChange={event => onChange({ title: event.target.value })} />
    <label>{t('chatSpace.scheduleMessage')}</label><TextInput aria-label={t('chatSpace.scheduleMessage')} value={draft.message} onChange={event => onChange({ message: event.target.value })} />
    <label>{t('chatSpace.scheduleAgent')}</label><Select aria-label={t('chatSpace.scheduleAgent')} value={draft.agentId} options={[...agents].map(([id, name]) => ({ value: id, label: `${name} (${t(ownAgentIds.has(id) ? 'chatSpace.owned' : 'chatSpace.shared')})` }))} placeholder={t('chatSpace.scheduleChooseAgent')} disabled={loading} onChange={agentId => onChange({ agentId })} />
    <label>{t('chatSpace.scheduleTarget')}</label><Select aria-label={t('chatSpace.scheduleTarget')} value={target.type} options={[
      { value: 'NEW_SESSION', label: t('chatSpace.scheduleNewSession') }, { value: 'CONTINUE', label: t('chatSpace.scheduleContinue') }, { value: 'BRANCH', label: t('chatSpace.scheduleBranch') },
    ]} onChange={value => {
      const type = value as Target['type']
      onChange({ target: type === 'NEW_SESSION' ? { type, environmentId: environments[0]?.id ?? '', cwd: '/' } : { type } })
    }} />
    {target.type === 'NEW_SESSION' ? <>
      <label>{t('chatSpace.scheduleEnvironment')}</label><Select aria-label={t('chatSpace.scheduleEnvironment')} value={target.environmentId ?? ''} options={environments.map(item => ({ value: item.id, label: `${item.name} (${t(item.own ? 'chatSpace.owned' : 'chatSpace.shared')})` }))} placeholder={t('chatSpace.scheduleChooseEnvironment')} disabled={loading} onChange={environmentId => onChange({ target: { ...target, environmentId } })} />
      <label>{t('chatSpace.scheduleCwd')}</label><TextInput aria-label={t('chatSpace.scheduleCwd')} value={target.cwd ?? ''} onChange={event => onChange({ target: { ...target, cwd: event.target.value } })} />
      <label>{t('chatSpace.scheduleGroup')}</label><Select aria-label={t('chatSpace.scheduleGroup')} value={target.groupId ?? ''} options={[{ value: '', label: t('chatSpace.scheduleRoot') }, ...groups]} onChange={groupId => onChange({ target: { ...target, groupId: groupId || undefined } })} />
    </> : <>
      <label>{t('chatSpace.scheduleThread')}</label><Select aria-label={t('chatSpace.scheduleThread')} value={target.threadId ?? ''} options={threads} placeholder={t('chatSpace.scheduleThreadHint')} onChange={threadId => onChange({ target: { ...target, threadId } })} />
      <p>{t('chatSpace.scheduleContinueHelp')}</p>
    </>}
    <label>{t('chatSpace.scheduleTrigger')}</label><Select aria-label={t('chatSpace.scheduleTrigger')} value={trigger.type} options={[{ value: 'REPEAT', label: t('chatSpace.scheduleRepeating') }, { value: 'ONCE', label: t('chatSpace.scheduleOnce') }]} onChange={value => triggerChange(value === 'ONCE' ? { type: 'ONCE', localDate: today(), time: '09:00', catchUpMinutes: trigger.catchUpMinutes ?? 10 } : repeatTrigger('DAILY', trigger.catchUpMinutes ?? 10))} />
    {trigger.type === 'ONCE' ? <>
      <label>{t('chatSpace.scheduleDate')}</label><TextInput aria-label={t('chatSpace.scheduleDate')} type="date" value={trigger.localDate ?? ''} onChange={event => triggerChange({ ...trigger, localDate: event.target.value })} />
      <label>{t('chatSpace.scheduleTime')}</label><TextInput aria-label={t('chatSpace.scheduleTime')} type="time" value={trigger.time ?? ''} onChange={event => triggerChange({ ...trigger, time: event.target.value })} />
    </> : <>
      <label>{t('chatSpace.scheduleFrequency')}</label><Select aria-label={t('chatSpace.scheduleFrequency')} value={trigger.frequency ?? 'DAILY'} options={[
        { value: 'DAILY', label: t('chatSpace.scheduleDaily') }, { value: 'WEEKDAYS', label: t('chatSpace.scheduleWeekdays') }, { value: 'WEEKLY', label: t('chatSpace.scheduleWeekly') }, { value: 'HOURLY', label: t('chatSpace.scheduleHourly') }, { value: 'CRON', label: t('chatSpace.scheduleCron') },
      ]} onChange={value => triggerChange(repeatTrigger(value as NonNullable<ScheduleTriggerDTO['frequency']>, trigger.catchUpMinutes ?? 10))} />
      {trigger.frequency === 'DAILY' || trigger.frequency === 'WEEKDAYS' || trigger.frequency === 'WEEKLY' ? <>
        <label>{t('chatSpace.scheduleTime')}</label><TextInput aria-label={t('chatSpace.scheduleTime')} type="time" value={trigger.time ?? ''} onChange={event => triggerChange({ ...trigger, time: event.target.value })} />
      </> : null}
      {trigger.frequency === 'WEEKLY' && <><label>{t('chatSpace.scheduleWeekday')}</label><Select aria-label={t('chatSpace.scheduleWeekday')} value={trigger.weekday ?? 'MONDAY'} options={weekdays.map(([value, labelKey]) => ({ value, label: t(labelKey) }))} onChange={weekday => triggerChange({ ...trigger, weekday })} /></>}
      {trigger.frequency === 'HOURLY' && <><label>{t('chatSpace.scheduleMinute')}</label><TextInput aria-label={t('chatSpace.scheduleMinute')} type="number" min={0} max={59} value={trigger.minute ?? 0} onChange={event => triggerChange({ ...trigger, minute: event.target.value === '' ? undefined : Number(event.target.value) })} /></>}
      {trigger.frequency === 'CRON' && <><label>{t('chatSpace.scheduleCronFive')}</label><TextInput aria-label={t('chatSpace.scheduleCronFive')} value={trigger.cron ?? ''} placeholder={t('chatSpace.scheduleCronPlaceholder')} onChange={event => triggerChange({ ...trigger, cron: event.target.value })} /></>}
    </>}
    <label>{t('chatSpace.scheduleTimeZone')}</label><TextInput aria-label={t('chatSpace.scheduleTimeZone')} value={draft.timeZone} placeholder={t('chatSpace.scheduleTimeZonePlaceholder')} onChange={event => onChange({ timeZone: event.target.value })} />
    <label>{t('chatSpace.scheduleCatchUp')}</label><TextInput aria-label={t('chatSpace.scheduleCatchUp')} type="number" min={0} max={1440} value={trigger.catchUpMinutes ?? 10} onChange={event => triggerChange({ ...trigger, catchUpMinutes: event.target.value === '' ? undefined : Number(event.target.value) })} />
    <p>{t('chatSpace.scheduleMissedRuns', { minutes: trigger.catchUpMinutes ?? 10 })}</p>
    {loading && <p>{t('chatSpace.loading')}</p>}{unavailable && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}{error && <FieldError role="alert">{error}</FieldError>}
    <div className="ui-name-dialog-actions"><Button variant="secondary" onClick={onCancel} disabled={busy}>{t('shared.cancel')}</Button><Button type="submit" loading={busy} disabled={busy || loading || unavailable}>{edit ? t('chatSpace.save') : t('chatSpace.scheduleCreate')}</Button></div>
  </form>
}

function ScheduleRow({ item, isCreator, isSpaceOwner, busy, onEdit, onToggle, onDelete, onRun, spaceId }: {
  item: Schedule; isCreator: boolean; isSpaceOwner: boolean; busy: boolean; onEdit: () => void; onToggle: () => void; onDelete: () => void; onRun: () => void; spaceId: string
}) {
  const { t } = useI18n()
  const [showHistory, setShowHistory] = useState(false)
  const runs = useInfiniteQuery({
    queryKey: [...scheduleKey(spaceId), item.id, 'runs'], enabled: showHistory, initialPageParam: undefined as string | undefined,
    queryFn: ({ signal, pageParam }) => request('GET /api/chat-spaces/{spaceId}/schedules/{id}/runs', {
      path: { spaceId, id: item.id }, query: pageParam ? { before: pageParam } : {},
    }, { signal }), getNextPageParam: page => page.olderCursor ?? undefined,
  })
  return <article className="chat-space-space-row">
    <div className="chat-space-space-asset"><strong>{item.title}</strong><span>{formatTrigger(item.trigger, t)} · {item.timeZone}</span><span>{item.nextDueAt != null ? `${t('chatSpace.scheduleNext')} ${new Date(item.nextDueAt).toLocaleString()}` : ''}</span><span>{t(item.enabled ? 'chatSpace.scheduleEnabled' : 'chatSpace.schedulePaused')}</span></div>
    <div className="chat-space-space-actions">
      {isCreator && <Button variant="secondary" size="compact" disabled={busy} onClick={onEdit}>{t('chatSpace.scheduleEdit')}</Button>}
      {(isCreator || (isSpaceOwner && item.enabled)) && <Button variant="secondary" size="compact" disabled={busy} onClick={onToggle}>{t(item.enabled ? 'chatSpace.schedulePause' : 'chatSpace.scheduleEnable')}</Button>}
      {isCreator && <Button variant="secondary" size="compact" disabled={busy} onClick={onRun}>{t('chatSpace.scheduleRun')}</Button>}
      {(isCreator || isSpaceOwner) && <Button variant="secondary" size="compact" disabled={busy} onClick={onDelete}>{t('chatSpace.delete')}</Button>}
      <Button variant="secondary" size="compact" onClick={() => setShowHistory(value => !value)}>{t('chatSpace.scheduleHistory')}</Button>
    </div>
    {showHistory && <div aria-label={t('chatSpace.scheduleRecords')}>
      {runs.isPending && <p>{t('chatSpace.loading')}</p>}
      {runs.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
      {runs.data?.pages.flatMap(page => page.items).length === 0 && <p>{t('chatSpace.scheduleNoRuns')}</p>}
      <ul>{runs.data?.pages.flatMap(page => page.items).map(record => <li key={record.id}>
        <strong>{record.result}</strong> · {record.id} · {t('chatSpace.scheduleRecordScheduled')} {new Date(record.scheduledAt).toLocaleString()} · {t('chatSpace.scheduleRecordStarted')} {record.startedAt != null ? new Date(record.startedAt).toLocaleString() : t('chatSpace.scheduleRecordNone')}
        {' · '}{t('chatSpace.scheduleRecordZone')} {record.timeZone}{' · '}{t('chatSpace.scheduleRecordActor')} {record.actorUserId}{' · '}{t('chatSpace.scheduleRecordReason')} {record.reason ?? t('chatSpace.scheduleRecordNone')}{' · '}{t('chatSpace.scheduleRecordOutput')} {record.outputThreadId ?? t('chatSpace.scheduleRecordNone')}
      </li>)}</ul>
      {runs.hasNextPage && <Button variant="secondary" size="compact" disabled={runs.isFetchingNextPage} onClick={() => void runs.fetchNextPage()}>{runs.isFetchingNextPage ? t('chatSpace.loading') : t('chatSpace.scheduleOlder')}</Button>}
    </div>}
  </article>
}

function formatTrigger(trigger: ScheduleTriggerDTO, t: ReturnType<typeof useI18n>['t']) {
  const time = trigger.time ?? ''
  if (trigger.type === 'ONCE') return t('chatSpace.scheduleOnceFormat', { date: trigger.localDate ?? '', time })
  switch (trigger.frequency) {
    case 'DAILY': return t('chatSpace.scheduleDailyFormat', { time })
    case 'WEEKDAYS': return t('chatSpace.scheduleWeekdaysFormat', { time })
    case 'WEEKLY': {
      const weekdayKey = weekdays.find(([day]) => day === trigger.weekday)?.[1]
      return t('chatSpace.scheduleWeeklyFormat', { weekday: weekdayKey ? t(weekdayKey) : '', time })
    }
    case 'HOURLY': return t('chatSpace.scheduleHourlyFormat', { minute: String(trigger.minute ?? 0).padStart(2, '0') })
    case 'CRON': return t('chatSpace.scheduleCronFormat', { expression: trigger.cron ?? '' })
    default: return ''
  }
}
