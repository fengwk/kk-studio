import { useEffect, useLayoutEffect, useState } from 'react'
import { Plus } from 'lucide-react'
import { skipToken, useInfiniteQuery, useQuery, useQueryClient } from '@tanstack/react-query'
import { createUuid } from '@/shared/lib/uuid'
import { ApiError, apiErrorDetail, isConflictError, request } from '@/shared/api/client'
import { dropDataOnRejection } from '@/shared/api/query-rejection'
import { apiErrorCategoryKey } from '@/shared/lib/user-facing-error'
import type {
  ChatSpaceDTO, ChatSpaceScheduleDTO, ChatSpaceScheduleDraftDTO, ChatSpaceSchedulePatchDTO,
  ChatSpaceScheduleRunDTO, ChatSpaceTreeDTO,
} from '@/shared/api/generated/contracts'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { formatBackendDate } from '@/shared/lib/date-format'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { chatSpaceKeys, workspaceCapabilityQuery } from './queries'
import { isAbsoluteSessionCwd } from './session-creation'
import { getChatSpaceTree, listSchedules } from './chat-space-api'
import { isChatSpaceWriteRejected, isVersionConflict } from './chat-space-action-retry'
import { ScheduleEditor } from './ScheduleEditor'
import { formatTrigger, repeatTrigger } from './schedule-trigger'
import { ownAgentsQuery } from '@/shared/api/catalog-queries'
import { queryKeys } from '@/shared/lib/query-keys'
import { agentSelectOptions } from '@/shared/lib/agent-groups'
import type { PlacementAgentChoices, PlacementChoices } from './useSpacePlacementOptions'
import './schedules-panel.css'

type Schedule = ChatSpaceScheduleDTO
type Draft = ChatSpaceScheduleDraftDTO
const RECHECK_SLACK_MS = 250
const OVERDUE_RECHECK_MS = 5_000
const MAX_TIMEOUT_MS = 2 ** 31 - 1
const hasIsoControl = (text: string) => Array.from(text).some(char => {
  const code = char.charCodeAt(0)
  return code <= 0x1f || (code >= 0x7f && code <= 0x9f)
})

export type ScheduleEdit = { editing?: Pick<Schedule, 'id' | 'version'>; draft: Draft }

export function SchedulesPanel({ spaces, currentSpaceId, userId, tree: currentTree, collapsed, drawerOpen, onOpenThread, initialEdit, onEditChange }: {
  initialEdit?: ScheduleEdit
  onEditChange?: (edit: ScheduleEdit | undefined) => void
  spaces: Pick<ChatSpaceDTO, 'id' | 'title'>[]; currentSpaceId?: string; userId: string; tree?: ChatSpaceTreeDTO; collapsed: boolean; drawerOpen: boolean
  onOpenThread: (spaceId: string, threadId: string) => void
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  const [editing, setEditing] = useState<ScheduleEdit['editing']>(initialEdit?.editing)
  const [draft, setDraft] = useState<Draft | undefined>(initialEdit?.draft)
  const [frozenCreation, setFrozenCreation] = useState<{ body: Draft; key: string }>()
  const pendingRunsKey = ['pending-schedule-runs', userId]
  const { data: pendingRuns } = useQuery<Map<string, string>>({ queryKey: pendingRunsKey, queryFn: skipToken, gcTime: Infinity })
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  useLayoutEffect(() => {
    onEditChange?.(draft && !busy && !frozenCreation ? { editing, draft } : undefined)
  }, [busy, draft, editing, frozenCreation, onEditChange])
  const schedules = useQuery({ queryKey: chatSpaceKeys.schedules(userId),
    queryFn: dropDataOnRejection(signal => listSchedules(signal)) })
  const { data, dataUpdatedAt, errorUpdatedAt, fetchStatus, refetch } = schedules
  let earliest = Infinity
  for (const { enabled, nextDueAt } of data ?? []) {
    if (enabled && nextDueAt != null && Number.isFinite(nextDueAt)) earliest = Math.min(earliest, nextDueAt)
  }
  useEffect(() => {
    if (!Number.isFinite(earliest) || fetchStatus !== 'idle') return
    const narrow = window.matchMedia?.('(max-width: 640px)')
    const visible = () => document.visibilityState === 'visible' && (narrow?.matches ? drawerOpen : !collapsed)
    // If the server still reports an overdue time (or the read failed), wait before checking again.
    const settledAt = Math.max(dataUpdatedAt, errorUpdatedAt)
    const recheckAt = earliest <= settledAt ? settledAt + OVERDUE_RECHECK_MS : earliest + RECHECK_SLACK_MS
    let timer: ReturnType<typeof setTimeout> | undefined
    function schedule() {
      clearTimeout(timer)
      if (!visible()) return
      timer = setTimeout(() => {
        if (!visible()) return
        if (Date.now() < recheckAt) schedule()
        else void refetch({ cancelRefetch: false })
      }, Math.min(MAX_TIMEOUT_MS, Math.max(0, recheckAt - Date.now())))
    }
    document.addEventListener('visibilitychange', schedule)
    narrow?.addEventListener?.('change', schedule)
    schedule()
    return () => {
      clearTimeout(timer)
      document.removeEventListener('visibilitychange', schedule)
      narrow?.removeEventListener?.('change', schedule)
    }
  }, [collapsed, dataUpdatedAt, drawerOpen, earliest, errorUpdatedAt, fetchStatus, refetch, userId])
  const spaceOptions = spaces.map(space => ({ value: space.id, label: space.title }))
  function hasTarget(item: Schedule) {
    if (!spaces.some(space => space.id === item.chatSpaceId)) return false
    const snapshot = item.chatSpaceId === currentSpaceId ? currentTree : undefined
    const { type, groupId, threadId } = item.target
    if (type === 'NEW_SESSION') return !groupId || !snapshot || snapshot.groups.some(group => group.id === groupId)
    return Boolean(threadId && (!snapshot || snapshot.sessions.some(session => session.threads.some(thread => thread.id === threadId))))
  }
  const target = draft?.target
  const spaceId = spaces.find(space => space.id === target?.spaceId)?.id ?? ''
  const remoteTree = useQuery({
    queryKey: ['schedule-target-tree', userId, spaceId],
    queryFn: dropDataOnRejection(signal => getChatSpaceTree(spaceId, signal)),
    enabled: Boolean(spaceId && spaceId !== currentSpaceId),
  })
  const tree = spaceId === currentSpaceId ? currentTree : remoteTree.data
  const agents = useQuery({ ...ownAgentsQuery, enabled: Boolean(draft) })
  const environments = useQuery({
    queryKey: queryKeys.environments.list,
    queryFn: dropDataOnRejection(signal => request('GET /api/platform/environments', {}, { signal })),
    enabled: Boolean(draft),
  })
  const owned = environments.data ?? []
  const agentChoices: PlacementAgentChoices = {
    status: agents.status,
    options: agentSelectOptions(agents.data ?? [], owned, {
      builtin: t('ai.catalog.group.builtin'), unavailable: t('ai.catalog.form.environmentUnavailable'),
      ownership: () => t('chatSpace.owned'),
    }),
    environmentByAgent: new Map(agents.data?.map(agent => [agent.id, agent.driver === 'local' ? agent.environmentId ?? null : null])),
  }
  const environmentChoices: PlacementChoices = {
    status: environments.status,
    labels: new Map(owned.map(env => [env.id, env.name])),
    options: owned.filter(env => env.status === 'READY').map(env => ({ value: env.id, label: `${env.name} (${t('chatSpace.owned')})` })),
  }
  const draftEnvironment = target?.type === 'NEW_SESSION' ? target.environmentId ?? '' : ''
  const workspaceCapability = useQuery(workspaceCapabilityQuery(spaceId, spaceId && owned.some(env => env.id === draftEnvironment) ? draftEnvironment : ''))
  const resourcesLoading = agents.isPending || environments.isPending || Boolean(spaceId && !tree && remoteTree.isPending)
  const resourcesError = agents.isError || environments.isError || (spaceId !== currentSpaceId && remoteTree.isError)
  const sessions = (tree?.sessions ?? []).filter(session => owned.some(env => env.id === session.environmentId))
  const threads = sessions.flatMap(item => item.threads.map(thread => ({
    value: thread.id, label: `${item.title || item.cwd || t('chatSpace.session')} / ${thread.title}`,
  })))
  const threadEnvironments = new Map<string, string>()
  for (const item of sessions) {
    for (const thread of item.threads) {
      threadEnvironments.set(thread.id, item.environmentId)
    }
  }
  const groups = (tree?.groups ?? []).map(group => ({ value: group.id, label: group.name }))
  const missingTarget = target?.spaceId && (!spaceId || (tree && (
    (target.groupId && !groups.some(group => group.value === target.groupId))
    || (target.threadId && environments.isSuccess && !threadEnvironments.has(target.threadId))
  )))
  if (draft && missingTarget && !busy && !frozenCreation) {
    setDraft({ ...draft, enabled: false, target: { type: draft.target.type } })
    setError(t('chatSpace.scheduleMissing'))
  }
  const change = (patch: Partial<Draft>) => {
    if (!frozenCreation) setDraft(current => current ? { ...current, ...patch } : current)
  }
  const closeEditor = () => { setDraft(undefined); setFrozenCreation(undefined); setError('') }
  const beginCreate = () => {
    setEditing(undefined); setError('')
    setDraft({ title: '', message: '', enabled: true, trigger: repeatTrigger('DAILY'), timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC', agentId: '', target: { type: 'NEW_SESSION', spaceId: currentSpaceId, environmentId: '', workspaceMode: 'MANAGED' } })
  }
  const beginEdit = (item: Schedule) => {
    setEditing({ id: item.id, version: item.version }); setError('')
    const valid = hasTarget(item)
    const nextTarget = valid ? { ...item.target, spaceId: item.chatSpaceId } : { type: item.target.type }
    setDraft({ title: item.title, message: item.message, enabled: valid && item.enabled, trigger: item.trigger, timeZone: item.timeZone, agentId: item.agentId, target: nextTarget })
  }
  async function refresh() { await client.invalidateQueries({ queryKey: chatSpaceKeys.schedules(userId) }) }
  async function showRequestError(failure: unknown, isEditing = false) {
    if (isConflictError(failure)) {
      const staleMessageKey = isEditing ? 'chatSpace.scheduleStaleEdit' : 'chatSpace.scheduleStaleVersion'
      setError(t(isVersionConflict(failure) ? staleMessageKey : 'chatSpace.scheduleConflict'))
      await refresh()
      return
    }
    if (failure instanceof ApiError && failure.reason === 'INVALID_SCHEDULE') {
      setError(t('chatSpace.scheduleInvalid'))
      return
    }
    const categoryKey = apiErrorCategoryKey(failure)
    setError(categoryKey ? t(categoryKey) : apiErrorDetail(failure) ?? t('shared.requestFailed'))
  }
  function validate(draft: Draft) {
    const value = { ...draft, title: draft.title.trim(), message: draft.message.trim(), timeZone: draft.timeZone.trim(), trigger: { ...draft.trigger, catchUpMinutes: draft.trigger.catchUpMinutes ?? 10 } }
    if (!value.title || !value.message || !value.agentId || !value.timeZone) { setError(t('chatSpace.scheduleRequired')); return }
    if (value.title.length > 256 || hasIsoControl(value.title)) { setError(t('chatSpace.scheduleTitleInvalid')); return }
    try { new Intl.DateTimeFormat('en', { timeZone: value.timeZone }) } catch { setError(t('chatSpace.scheduleEnterTimeZone')); return }
    const trigger = value.trigger
    if (trigger.catchUpMinutes < 0 || trigger.catchUpMinutes > 1440) { setError(t('chatSpace.scheduleCatchUpRange')); return }
    if (trigger.type === 'ONCE' && (!trigger.localDate || !trigger.time)) { setError(t('chatSpace.scheduleChooseDateTime')); return }
    if (trigger.type === 'REPEAT' && trigger.frequency === 'WEEKLY' && !trigger.weekday) { setError(t('chatSpace.scheduleChooseWeekday')); return }
    if (trigger.type === 'REPEAT' && trigger.frequency === 'CRON' && trigger.cron?.trim().split(/\s+/).length !== 5) { setError(t('chatSpace.scheduleEnterCron')); return }
    if (trigger.type === 'REPEAT' && trigger.frequency === 'HOURLY' && (trigger.minute == null || trigger.minute < 0 || trigger.minute > 59)) { setError(t('chatSpace.scheduleMinuteRange')); return }
    if (!spaceId || !agentChoices.options.some(option => option.value === value.agentId && !option.disabled)) {
      setError(t('chatSpace.scheduleRequired')); return
    }
    const boundEnvironmentId = agentChoices.environmentByAgent?.get(value.agentId)
    let cleanTarget: Draft['target']
    if (value.target.type === 'NEW_SESSION') {
      if (boundEnvironmentId) {
        if (value.target.environmentId !== boundEnvironmentId) { setError(t('chatSpace.scheduleTargetRequired')); return }
        if (!environmentChoices.options.some(option => option.value === boundEnvironmentId)) {
          setError(t('chatSpace.agentEnvironmentUnavailable', { name: environmentChoices.labels?.get(boundEnvironmentId) ?? boundEnvironmentId }))
          return
        }
      }
      if (!environmentChoices.options.some(option => option.value === value.target.environmentId)
        || (value.target.groupId && !groups.some(group => group.value === value.target.groupId))) {
        setError(t('chatSpace.scheduleTargetRequired')); return
      }
      const group = value.target.groupId ? { groupId: value.target.groupId } : {}
      if (value.target.workspaceMode === 'MANAGED') {
        if (workspaceCapability.data?.available !== true) { setError(t('chatSpace.workspaceManagedUnavailable')); return }
        cleanTarget = { type: 'NEW_SESSION', spaceId, environmentId: value.target.environmentId, workspaceMode: 'MANAGED', ...group }
      } else if (value.target.workspaceMode === 'EXISTING' && isAbsoluteSessionCwd(value.target.cwd?.trim() ?? '')) {
        cleanTarget = { type: 'NEW_SESSION', spaceId, environmentId: value.target.environmentId, workspaceMode: 'EXISTING', cwd: value.target.cwd!.trim(), ...group }
      } else {
        setError(t('chatSpace.scheduleTargetRequired')); return
      }
    } else {
      if (!threads.some(thread => thread.value === value.target.threadId)) { setError(t('chatSpace.scheduleThreadRequired')); return }
      const targetEnvironment = value.target.threadId ? threadEnvironments.get(value.target.threadId) : undefined
      if (boundEnvironmentId && targetEnvironment && boundEnvironmentId !== targetEnvironment) {
        setError(t('chatSpace.scheduleAgentEnvironmentMismatch'))
        return
      }
      // CONTINUE and BRANCH resolve the selected branch's placement and never carry a directory mode or path.
      cleanTarget = { type: value.target.type, threadId: value.target.threadId }
    }
    return { ...value, target: cleanTarget }
  }
  async function create({ body, key }: { body: Draft; key: string }) {
    try {
      await request('POST /api/schedules', { body }, { idempotencyKey: key })
    } catch (failure) {
      if (isChatSpaceWriteRejected(failure, Boolean(frozenCreation))) {
        setFrozenCreation(undefined)
        await showRequestError(failure)
      } else {
        setFrozenCreation({ body, key })
        setError(t('chatSpace.createOutcomeUnknown'))
      }
      return
    }
    closeEditor()
    await refresh()
  }
  async function save() {
    if (!draft || busy || (!frozenCreation && (resourcesLoading || resourcesError))) return
    const value = frozenCreation?.body ?? validate(draft)
    if (!value) return
    setBusy(true); setError('')
    try {
      if (editing) {
        const body: ChatSpaceSchedulePatchDTO = { expectedVersion: editing.version, ...value }
        try {
          await request('PATCH /api/schedules/{id}', { path: { id: editing.id }, body })
          await refresh(); setDraft(undefined)
        } catch (failure) { await showRequestError(failure, true) }
      } else {
        await create(frozenCreation ?? { body: value, key: createUuid() })
      }
    } finally { setBusy(false) }
  }
  async function toggle(item: Schedule) {
    setBusy(true); setError('')
    try {
      await request('PATCH /api/schedules/{id}', { path: { id: item.id }, body: { expectedVersion: item.version, enabled: !item.enabled } })
      await refresh()
    } catch (failure) { await showRequestError(failure) } finally { setBusy(false) }
  }
  async function remove(item: Schedule) {
    setBusy(true); setError('')
    try {
      await request('DELETE /api/schedules/{id}', { path: { id: item.id }, query: { expectedVersion: item.version } })
      await refresh()
    } catch (failure) { await showRequestError(failure) } finally { setBusy(false) }
  }
  async function run(item: Schedule) {
    const pendingKey = client.getQueryData<Map<string, string>>(pendingRunsKey)?.get(item.id)
    const key = pendingKey ?? createUuid()
    client.setQueryData<Map<string, string>>(pendingRunsKey, previous => new Map(previous).set(item.id, key))
    let outcomeUnknown = false
    setBusy(true); setError('')
    try {
      try {
        await request('POST /api/schedules/{id}/runs', { path: { id: item.id } }, { idempotencyKey: key })
      } catch (failure) {
        outcomeUnknown = !isChatSpaceWriteRejected(failure, pendingKey != null)
        await showRequestError(failure)
        return
      }
      await client.invalidateQueries({ queryKey: [...chatSpaceKeys.schedules(userId), item.id, 'runs'] })
    } finally {
      if (!outcomeUnknown) {
        client.setQueryData<Map<string, string>>(pendingRunsKey, previous => {
          if (previous?.get(item.id) !== key) return previous
          const next = new Map(previous)
          next.delete(item.id)
          return next
        })
      }
      setBusy(false)
    }
  }

  return <section className="chat-space-schedules">
    <div className="chat-space-schedule-toolbar">
      <Button variant="secondary" size="compact" className="chat-space-touch" onClick={beginCreate} disabled={busy}>
        <Plus aria-hidden="true" />{t('chatSpace.scheduleCreate')}
      </Button>
    </div>
    {schedules.isPending && <LoadingIndicator label={t('chatSpace.loading')} />}
    {schedules.isError && <StateBlock tone="danger" title={t('shared.requestFailed')}
      action={<Button onClick={() => void schedules.refetch()}>{t('shared.retry')}</Button>} />}
    {schedules.isSuccess && schedules.data.length === 0 && <p className="chat-space-section-note">{t('chatSpace.scheduleEmpty')}</p>}
    {schedules.data?.map(item => <ScheduleRow key={item.id} item={item} valid={hasTarget(item)} writeDisabled={busy} retryRun={pendingRuns?.has(item.id) ?? false}
      onEdit={() => beginEdit(item)} onToggle={() => void toggle(item)} onDelete={() => void remove(item)} onRun={() => void run(item)} userId={userId} onOpenThread={threadId => { if (item.chatSpaceId) onOpenThread(item.chatSpaceId, threadId) }} />)}
    {error && !draft && <FieldError role="alert">{error}</FieldError>}
    {draft && <ScheduleEditor spaces={spaceOptions} spaceId={spaceId} draft={draft} edit={Boolean(editing)} loading={resourcesLoading} unavailable={resourcesError}
      agents={agentChoices} environments={environmentChoices} threadEnvironments={threadEnvironments}
      threads={threads} groups={groups} onChange={change} onSave={() => void save()} onCancel={closeEditor} busy={busy} retryOnly={Boolean(frozenCreation)} error={error} />}
  </section>
}

function ScheduleRow({ item, valid, writeDisabled, retryRun, onEdit, onToggle, onDelete, onRun, userId, onOpenThread }: {
  item: Schedule; valid: boolean; writeDisabled: boolean; retryRun: boolean; onEdit: () => void; onToggle: () => void; onDelete: () => void; onRun: () => void; userId: string; onOpenThread: (threadId: string) => void
}) {
  const { t } = useI18n()
  const [showHistory, setShowHistory] = useState(false)
  const runs = useInfiniteQuery({
    queryKey: [...chatSpaceKeys.schedules(userId), item.id, 'runs'], enabled: showHistory, initialPageParam: undefined as string | undefined,
    queryFn: context => dropDataOnRejection(signal => request('GET /api/schedules/{id}/runs', {
      path: { id: item.id }, query: context.pageParam ? { before: context.pageParam } : {},
    }, { signal }))(context), getNextPageParam: page => page.olderCursor ?? undefined,
  })
  return <article className="chat-space-schedule-row">
    <div className="chat-space-space-asset"><strong>{item.title}</strong><span>{formatTrigger(item.trigger, t)} · {item.timeZone}</span><span>{item.nextDueAt != null ? `${t('chatSpace.scheduleNext')} ${formatBackendDate(item.nextDueAt)}` : ''}</span><span>{t(item.enabled ? 'chatSpace.scheduleEnabled' : 'chatSpace.schedulePaused')}</span></div>
    {!valid && <p>{t('chatSpace.scheduleMissing')}</p>}
    <div className="chat-space-space-actions">
      <Button variant="secondary" size="compact" disabled={writeDisabled} onClick={onEdit}>{t('chatSpace.scheduleEdit')}</Button>
      <Button variant="secondary" size="compact" disabled={writeDisabled || !valid} onClick={onToggle}>{t(item.enabled ? 'chatSpace.schedulePause' : 'chatSpace.scheduleEnable')}</Button>
      <Button variant="secondary" size="compact" disabled={writeDisabled || !valid} onClick={onRun}>{t(retryRun ? 'chatSpace.retryRun' : 'chatSpace.scheduleRun')}</Button>
      <Button variant="secondary" size="compact" disabled={writeDisabled} onClick={onDelete}>{t('chatSpace.delete')}</Button>
      <Button variant="secondary" size="compact" onClick={() => setShowHistory(value => !value)}>{t('chatSpace.scheduleHistory')}</Button>
    </div>
    {showHistory && <div aria-label={t('chatSpace.scheduleRecords')}>
      {runs.isPending && <LoadingIndicator label={t('chatSpace.loading')} />}
      {runs.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
      {runs.data?.pages.flatMap(page => page.items).length === 0 && <p>{t('chatSpace.scheduleNoRuns')}</p>}
      <ul>{runs.data?.pages.flatMap(page => page.items).map(record => <ScheduleRunRow key={record.id} record={record} onOpenThread={onOpenThread} />)}</ul>
      {runs.hasNextPage && <Button variant="secondary" size="compact" loading={runs.isFetchingNextPage} onClick={() => void runs.fetchNextPage()}>{t('chatSpace.scheduleOlder')}</Button>}
    </div>}
  </article>
}

function ScheduleRunRow({ record, onOpenThread }: { record: ChatSpaceScheduleRunDTO; onOpenThread: (threadId: string) => void }) {
  const { t } = useI18n()
  const { outputThreadId } = record
  const scheduled = formatBackendDate(record.scheduledAt)
  const started = record.startedAt == null ? scheduled : formatBackendDate(record.startedAt)
  return <li>
    <strong>{t(`chatSpace.scheduleResult.${record.result}`)}</strong>
    {' · '}{scheduled}
    {started !== scheduled && ` · ${t('chatSpace.scheduleRunStarted', { time: started })}`}
    {record.result !== 'SUBMITTED' && ` · ${t(runReasonKey(record.reason))}`}
    {outputThreadId && <Button variant="secondary" size="compact" onClick={() => onOpenThread(outputThreadId)}>
      {t('chatSpace.scheduleOpenThread')}
    </Button>}
  </li>
}

/** 服务端只记录原因码；未列出的原因都来自目标、Agent 或权限的变化。 */
function runReasonKey(reason: string | null | undefined): TranslationKey {
  switch (reason) {
    case 'BUSY': return 'chatSpace.scheduleReason.busy'
    case 'EXPIRED': return 'chatSpace.scheduleReason.expired'
    case 'ENVIRONMENT_OFFLINE':
    case 'ENVIRONMENT_UNAVAILABLE': return 'chatSpace.scheduleReason.environment'
    case 'CWD_PROBE_FAILED': return 'chatSpace.scheduleReason.cwd'
    default: return 'chatSpace.scheduleReason.changed'
  }
}
