import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useId, useMemo, useRef, useState, type FormEvent } from 'react'
import { normalizeThreadName } from '@/features/thread/thread-name'
import { HostDirectoryField } from '@/features/chat-space/HostDirectoryField'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { ApiError, apiErrorDetail, request } from '@/shared/api/client'
import type { ChatSpaceDTO, ChatSpaceForksRequest, ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'

type GroupItem = ChatSpaceTreeDTO['groups'][number]

function formatFolderOptions(groups: GroupItem[]): { value: string; label: string }[] {
  const byId = new Map(groups.map(group => [group.id, group]))
  const children = new Map<string | null, GroupItem[]>()
  for (const group of groups) {
    const parentId = group.parentId && byId.has(group.parentId) ? group.parentId : null
    const list = children.get(parentId) ?? []
    list.push(group)
    children.set(parentId, list)
  }
  const result: { value: string; label: string }[] = []
  function visit(parentId: string | null, prefix: string) {
    const siblings = [...(children.get(parentId) ?? [])].sort((a, b) => a.position - b.position)
    for (const group of siblings) {
      const label = prefix ? `${prefix} / ${group.name}` : group.name
      result.push({ value: group.id, label })
      visit(group.id, label)
    }
  }
  visit(null, '')
  return result
}

export function ForkSessionDialog({ space, sourceSessionId, sourceThreadId, turnEndEntryId, title, placement,
  hasUnsent, onCreated, onClose }: {
  space: ChatSpaceDTO
  sourceSessionId: string
  sourceThreadId: string
  turnEndEntryId: string
  title: string
  placement: { environmentId: string; cwd: string }
  hasUnsent: boolean
  onCreated: (threadId: string) => void
  onClose: () => void
}) {
  const { t } = useI18n()
  const inputId = useId()
  const inputRef = useRef<HTMLInputElement>(null)
  const cache = useQueryClient()
  const [name, setName] = useState(title)
  const [groupSelection, setGroupSelection] = useState<string>()
  const [environmentId, setEnvironmentId] = useState(placement.environmentId)
  const [cwd, setCwd] = useState(placement.cwd)
  const [continueWithoutDraft, setContinueWithoutDraft] = useState(false)
  const [frozen, setFrozen] = useState<{ body: ChatSpaceForksRequest; key: string }>()
  const normalizedTitle = normalizeThreadName(name)
  const tree = useQuery({
    queryKey: chatSpaceKeys.tree(space.id),
    queryFn: ({ signal }) => request('GET /api/chat-spaces/{spaceId}/tree', { path: { spaceId: space.id } }, { signal }),
  })
  const sourceGroupId = useMemo(
    () => tree.data?.items.find(item => item.harnessSessionId === sourceSessionId)?.groupId ?? '',
    [sourceSessionId, tree.data?.items],
  )
  const selectedGroupId = groupSelection ?? sourceGroupId
  const groupOptions = useMemo(
    () => [{ value: '', label: t('chatSpace.scheduleRoot') }, ...formatFolderOptions(tree.data?.groups ?? [])],
    [t, tree.data?.groups],
  )
  const environments = useQuery({
    queryKey: [...chatSpaceKeys.space(space.id), 'environments'],
    queryFn: ({ signal }) => request('GET /api/chat-spaces/{spaceId}/environments', { path: { spaceId: space.id } }, { signal }),
  })
  const readyEnvironments = useMemo(() => (environments.data ?? []).filter(item => item.ready), [environments.data])
  const inheritedEnvironmentOffline = environmentId === placement.environmentId
    && environments.data?.some(item => item.id === placement.environmentId && !item.ready) === true
  const mutation = useMutation({
    mutationFn: ({ body, key }: { body: ChatSpaceForksRequest; key: string }) => request(
      'POST /api/chat-spaces/{spaceId}/forks', { path: { spaceId: space.id }, body }, { idempotencyKey: key },
    ),
    retry: false,
    onSuccess: () => { void cache.invalidateQueries({ queryKey: chatSpaceKeys.tree(space.id) }) },
    onError: failure => {
      if (failure instanceof ApiError && failure.status != null && failure.status >= 400 && failure.status < 500) {
        setFrozen(undefined)
      }
    },
  })
  useEffect(() => { inputRef.current?.select() }, [])

  const error = frozen && !mutation.isPending ? t('chatSpace.createOutcomeUnknown')
    : mutation.error ? apiErrorDetail(mutation.error) ?? mutation.error.message
      : null
  const absoluteCwd = /^(\/|[A-Za-z]:[\\/]|[\\/]{2}[^\\/])/.test(cwd.trim())
  const canCreate = normalizedTitle != null && (!hasUnsent || continueWithoutDraft)
    && absoluteCwd && readyEnvironments.some(item => item.id === environmentId)
  const disabled = mutation.isPending || frozen != null

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (mutation.isPending) return
    const attempt = frozen ?? (canCreate && normalizedTitle ? {
      body: {
        sourceSessionId, sourceThreadId, turnEndEntryId, title: normalizedTitle,
        environmentId, cwd,
        ...(selectedGroupId ? { groupId: selectedGroupId } : {}),
      },
      key: createUuid(),
    } : undefined)
    if (!attempt) return
    setFrozen(attempt)
    mutation.mutate(attempt, { onSuccess: ({ threadId }) => onCreated(threadId) })
  }

  const environmentOptions = readyEnvironments.map(item => ({ value: item.id, label: item.name }))

  return <Dialog title={t('ai.chat.branch.forkSession')}
    className="modal-touch-target" onClose={onClose} pending={mutation.isPending} initialFocusSelector="input">
    <form className="modal-body turn-cut-form" onSubmit={submit}>
      <div className="turn-cut-field">
        <FieldLabel required htmlFor={inputId}>{t('ai.runtime.branch.sessionName')}</FieldLabel>
        <TextInput ref={inputRef} id={inputId} value={name} required disabled={disabled}
          aria-invalid={error != null} aria-describedby={error ? `${inputId}-error` : undefined}
          onChange={event => setName(event.target.value)} />
      </div>
      <div className="turn-cut-field">
        <FieldLabel htmlFor={`${inputId}-group`}>{t('chatSpace.scheduleGroup')}</FieldLabel>
        <Select id={`${inputId}-group`} aria-label={t('chatSpace.scheduleGroup')} value={selectedGroupId}
          options={groupOptions} disabled={disabled || tree.isError}
          onChange={setGroupSelection} />
      </div>
      <div className="turn-cut-field">
        <FieldLabel required htmlFor={`${inputId}-environment`}>{t('ai.runtime.branch.forkEnvironment')}</FieldLabel>
        <Select id={`${inputId}-environment`} aria-label={t('ai.runtime.branch.forkEnvironment')} value={environmentId}
          options={environmentOptions} disabled={disabled || environments.isError || environmentOptions.length === 0}
          aria-describedby={inheritedEnvironmentOffline ? `${inputId}-environment-error` : undefined}
          placeholder={t('chatSpace.scheduleChooseEnvironment')} onChange={next => { if (next !== environmentId) { setEnvironmentId(next); setCwd('') } }} />
        {inheritedEnvironmentOffline && <FieldError id={`${inputId}-environment-error`} role="alert">
          {t('chatSpace.forkInheritedEnvironmentOffline')}{readyEnvironments.length === 0 ? ` ${t('chatSpace.sessionNoEnvironment')}` : ''}
        </FieldError>}
      </div>
      <div className="turn-cut-field">
        <FieldLabel required htmlFor={`${inputId}-cwd`}>{t('ai.runtime.branch.forkCwd')}</FieldLabel>
        <HostDirectoryField key={environmentId} id={`${inputId}-cwd`} label={t('ai.runtime.branch.forkCwd')}
          spaceId={space.id} environmentId={readyEnvironments.find(item => item.id === environmentId)?.id}
          value={cwd} disabled={disabled || environments.isError} onChange={setCwd} />
      </div>
      <p className="chat-space-space-hint">{t('ai.runtime.branch.yoloStartsOff')}</p>
      {hasUnsent && <Checkbox checked={continueWithoutDraft} onChange={setContinueWithoutDraft}
        disabled={disabled} label={t('ai.runtime.branch.continueWithoutDraft')} />}
      {environments.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
      {error && <FieldError id={`${inputId}-error`} role="alert">{error}</FieldError>}
      <div className="turn-cut-actions">
        <Button type="button" variant="secondary" onClick={onClose} disabled={mutation.isPending}>{t('shared.cancel')}</Button>
        <Button type="submit" disabled={!frozen && (!canCreate || environments.isPending || environments.isError)} loading={mutation.isPending}>
          {t(frozen ? 'chatSpace.retryCreation' : 'ai.runtime.branch.create')}
        </Button>
      </div>
    </form>
  </Dialog>
}
