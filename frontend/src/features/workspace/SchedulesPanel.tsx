import { useMemo, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { createUuid } from '@/shared/lib/uuid'
import { agentService } from '@/shared/api/agent-service'
import { request } from '@/shared/api/client'
import type {
  ChatSpaceMemberDTO, ChatSpaceScheduleDTO, ChatSpaceScheduleDraftDTO, ChatSpaceSchedulePatchDTO,
  ChatSpaceScheduleTargetDTO, ChatSpaceTreeDTO,
} from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { Select } from '@/shared/ui/controls/Select'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { workspaceKeys } from './queries'
import { isAbsoluteSessionCwd } from './session-creation'
import { listChatSpaceAgents, listChatSpaceEnvironments, listChatSpaceMembers } from './workspace-api'

type Target = ChatSpaceScheduleTargetDTO
type Schedule = ChatSpaceScheduleDTO
type Draft = ChatSpaceScheduleDraftDTO
const scheduleKey = (spaceId: string) => [...workspaceKeys.space(spaceId), 'schedules']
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
  const members = useQuery({ queryKey: [...workspaceKeys.space(spaceId), 'members'], enabled: open, queryFn: ({ signal }) => listChatSpaceMembers(spaceId, signal) })
  const environments = useQuery({ queryKey: [...workspaceKeys.space(spaceId), 'environments'], enabled: Boolean(draft), queryFn: ({ signal }) => listChatSpaceEnvironments(spaceId, signal) })
  const sharedAgents = useQuery({ queryKey: [...workspaceKeys.space(spaceId), 'agents'], enabled: Boolean(draft), queryFn: ({ signal }) => listChatSpaceAgents(spaceId, signal) })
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
    value: branch.id, label: `${item.sessionTitle ?? item.cwd ?? t('workspace.session')} / ${branch.title}`,
  })))
  const groups = tree.groups.map(group => ({ value: group.id, label: group.name }))
  const change = (patch: Partial<Draft>) => setDraft(current => current ? { ...current, ...patch } : current)
  const beginCreate = () => {
    setEditing(undefined); setError('')
    setDraft({ title: '', message: '', enabled: true, trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00' }, timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC', agentId: '', target: { type: 'NEW_SESSION', environmentId: '', cwd: '/' } })
  }
  const beginEdit = (item: Schedule) => { setEditing(item); setError(''); setDraft({ title: item.title, message: item.message, enabled: item.enabled, trigger: item.trigger, timeZone: item.timeZone, agentId: item.agentId, target: item.target }) }
  async function refresh() { await client.invalidateQueries({ queryKey: scheduleKey(spaceId) }) }
  async function save() {
    if (!draft || busy || resourcesLoading || resourcesError) return
    const value = { ...draft, title: draft.title.trim(), message: draft.message.trim() }
    if (!value.title || !value.message || !value.agentId) { setError(t('workspace.scheduleRequired')); return }
    if (value.target.type === 'NEW_SESSION' && (!value.target.environmentId || !isAbsoluteSessionCwd(value.target.cwd?.trim() ?? ''))) { setError(t('workspace.scheduleTargetRequired')); return }
    if (value.target.type !== 'NEW_SESSION' && !threads.some(thread => thread.value === value.target.threadId)) { setError(t('workspace.scheduleThreadRequired')); return }
    setBusy(true); setError('')
    try {
      if (editing) {
        const body: ChatSpaceSchedulePatchDTO = { expectedVersion: editing.version, ...value }
        await request('PATCH /api/chat-spaces/{spaceId}/schedules/{id}', { path: { spaceId, id: editing.id }, body })
      } else {
        await request('POST /api/chat-spaces/{spaceId}/schedules', { path: { spaceId }, body: value }, { idempotencyKey: createUuid() })
      }
      await refresh(); setDraft(undefined)
    } catch { setError(t('shared.requestFailed')) } finally { setBusy(false) }
  }
  async function toggle(item: Schedule) {
    setBusy(true); setError('')
    try {
      await request('PATCH /api/chat-spaces/{spaceId}/schedules/{id}', { path: { spaceId, id: item.id }, body: { expectedVersion: item.version, enabled: !item.enabled } })
      await refresh()
    } catch { setError(t('shared.requestFailed')) } finally { setBusy(false) }
  }
  async function remove(item: Schedule) {
    setBusy(true); setError('')
    try {
      await request('DELETE /api/chat-spaces/{spaceId}/schedules/{id}', { path: { spaceId, id: item.id }, query: { expectedVersion: item.version } })
      await refresh()
    } catch { setError(t('shared.requestFailed')) } finally { setBusy(false) }
  }
  async function run(item: Schedule) {
    setBusy(true); setError('')
    try {
      await request('POST /api/chat-spaces/{spaceId}/schedules/{id}/runs', { path: { spaceId, id: item.id } }, { idempotencyKey: createUuid() })
      await client.invalidateQueries({ queryKey: [...scheduleKey(spaceId), item.id, 'runs'] })
    } catch { setError(t('shared.requestFailed')) } finally { setBusy(false) }
  }

  return <section className="workspace-schedules">
    <Button variant="secondary" size="compact" onClick={() => { setOpen(true); setError('') }}>{t('workspace.schedules')}</Button>
    {open && <Dialog title={t('workspace.schedules')} className="modal-touch-target" onClose={() => { if (!busy) { setOpen(false); setDraft(undefined) } }} pending={busy}>
      <div className="modal-body workspace-space-fields">
        <Button onClick={beginCreate}>{t('workspace.scheduleCreate')}</Button>
        {schedules.isPending && <p>{t('workspace.loading')}</p>}
        {schedules.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
        {members.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
        {schedules.data?.length === 0 && <p>{t('workspace.scheduleEmpty')}</p>}
        {schedules.data?.map(item => <ScheduleRow key={item.id} item={item} isCreator={item.ownerUserId === userId} isSpaceOwner={isSpaceOwner} busy={busy}
          onEdit={() => beginEdit(item)} onToggle={() => void toggle(item)} onDelete={() => void remove(item)} onRun={() => void run(item)} spaceId={spaceId} />)}
        {error && <FieldError role="alert">{error}</FieldError>}
      </div>
      {draft && <ScheduleEditor draft={draft} edit={Boolean(editing)} loading={resourcesLoading} unavailable={resourcesError}
        agents={agents} ownAgentIds={ownAgentIds} environments={onlineEnvironments.map(item => ({ id: item.id, name: item.name, own: item.ownerId === userId }))}
        threads={threads} groups={groups} onChange={change} onSave={() => void save()} onCancel={() => setDraft(undefined)} busy={busy} error={error} />}
    </Dialog>}
  </section>
}

function ScheduleEditor({ draft, edit, loading, unavailable, agents, ownAgentIds, environments, threads, groups, onChange, onSave, onCancel, busy, error }: {
  draft: Draft; edit: boolean; loading: boolean; unavailable: boolean; agents: Map<string, string>; ownAgentIds: Set<string>
  environments: { id: string; name: string; own: boolean }[]; threads: { value: string; label: string }[]; groups: { value: string; label: string }[]; onChange: (patch: Partial<Draft>) => void; onSave: () => void; onCancel: () => void; busy: boolean; error: string
}) {
  const { t } = useI18n()
  const target = draft.target
  return <form className="workspace-space-fields" onSubmit={event => { event.preventDefault(); onSave() }}>
    <label>{t('workspace.scheduleTitle')}</label><TextInput aria-label={t('workspace.scheduleTitle')} value={draft.title} onChange={event => onChange({ title: event.target.value })} />
    <label>{t('workspace.scheduleMessage')}</label><TextInput aria-label={t('workspace.scheduleMessage')} value={draft.message} onChange={event => onChange({ message: event.target.value })} />
    <label>{t('workspace.scheduleAgent')}</label><Select aria-label={t('workspace.scheduleAgent')} value={draft.agentId} options={[...agents].map(([id, name]) => ({ value: id, label: `${name} (${t(ownAgentIds.has(id) ? 'workspace.owned' : 'workspace.shared')})` }))} placeholder={t('workspace.scheduleChooseAgent')} disabled={loading} onChange={agentId => onChange({ agentId })} />
    <label>{t('workspace.scheduleTarget')}</label><Select aria-label={t('workspace.scheduleTarget')} value={target.type} options={[
      { value: 'NEW_SESSION', label: t('workspace.scheduleNewSession') }, { value: 'CONTINUE', label: t('workspace.scheduleContinue') }, { value: 'BRANCH', label: t('workspace.scheduleBranch') },
    ]} onChange={value => {
      const type = value as Target['type']
      onChange({ target: type === 'NEW_SESSION' ? { type, environmentId: environments[0]?.id ?? '', cwd: '/' } : { type } })
    }} />
    {target.type === 'NEW_SESSION' ? <>
      <label>{t('workspace.scheduleEnvironment')}</label><Select aria-label={t('workspace.scheduleEnvironment')} value={target.environmentId ?? ''} options={environments.map(item => ({ value: item.id, label: `${item.name} (${t(item.own ? 'workspace.owned' : 'workspace.shared')})` }))} placeholder={t('workspace.scheduleChooseEnvironment')} disabled={loading} onChange={environmentId => onChange({ target: { ...target, environmentId } })} />
      <label>{t('workspace.scheduleCwd')}</label><TextInput aria-label={t('workspace.scheduleCwd')} value={target.cwd ?? ''} onChange={event => onChange({ target: { ...target, cwd: event.target.value } })} />
      <Select aria-label={t('workspace.scheduleGroup')} value={target.groupId ?? ''} options={[{ value: '', label: t('workspace.scheduleRoot') }, ...groups]} onChange={groupId => onChange({ target: { ...target, groupId: groupId || undefined } })} />
    </> : <Select aria-label={t('workspace.scheduleThread')} value={target.threadId ?? ''} options={threads} placeholder={t('workspace.scheduleThreadHint')} onChange={threadId => onChange({ target: { ...target, threadId } })} />}
    <label>{t('workspace.scheduleTime')}</label><TextInput aria-label={t('workspace.scheduleTime')} type="time" value={draft.trigger.time ?? '09:00'} onChange={event => onChange({ trigger: { type: 'REPEAT', frequency: 'DAILY', time: event.target.value } })} />
    {loading && <p>{t('workspace.loading')}</p>}{unavailable && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}{error && <FieldError role="alert">{error}</FieldError>}
    <div className="ui-name-dialog-actions"><Button variant="secondary" onClick={onCancel} disabled={busy}>{t('shared.cancel')}</Button><Button type="submit" loading={busy} disabled={busy || loading || unavailable}>{edit ? t('workspace.save') : t('workspace.scheduleCreate')}</Button></div>
  </form>
}

function ScheduleRow({ item, isCreator, isSpaceOwner, busy, onEdit, onToggle, onDelete, onRun, spaceId }: {
  item: Schedule; isCreator: boolean; isSpaceOwner: boolean; busy: boolean; onEdit: () => void; onToggle: () => void; onDelete: () => void; onRun: () => void; spaceId: string
}) {
  const { t } = useI18n()
  const runs = useQuery({ queryKey: [...scheduleKey(spaceId), item.id, 'runs'], enabled: false,
    queryFn: ({ signal }) => request('GET /api/chat-spaces/{spaceId}/schedules/{id}/runs', { path: { spaceId, id: item.id } }, { signal }) })
  return <article className="workspace-space-row">
    <div className="workspace-space-asset"><strong>{item.title}</strong><span>{item.timeZone} · {item.trigger.time ?? ''}</span><span>{t(item.enabled ? 'workspace.scheduleEnabled' : 'workspace.schedulePaused')}</span></div>
    <div className="workspace-space-actions">
      {isCreator && <Button variant="secondary" size="compact" disabled={busy} onClick={onEdit}>{t('workspace.scheduleEdit')}</Button>}
      {(isCreator || (isSpaceOwner && item.enabled)) && <Button variant="secondary" size="compact" disabled={busy} onClick={onToggle}>{t(item.enabled ? 'workspace.schedulePause' : 'workspace.scheduleEnable')}</Button>}
      {isCreator && <Button variant="secondary" size="compact" disabled={busy} onClick={onRun}>{t('workspace.scheduleRun')}</Button>}
      {(isCreator || isSpaceOwner) && <Button variant="secondary" size="compact" disabled={busy} onClick={onDelete}>{t('workspace.delete')}</Button>}
      <Button variant="secondary" size="compact" onClick={() => void runs.refetch()}>{t('workspace.scheduleHistory')}</Button>
    </div>
    {runs.data && <ul>{runs.data.items.map(run => <li key={run.id}>{new Date(run.scheduledAt).toLocaleString()} · {run.result}{run.reason ? ` · ${run.reason}` : ''}</li>)}</ul>}
    {runs.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
  </article>
}
