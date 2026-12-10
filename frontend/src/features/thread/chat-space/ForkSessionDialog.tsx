import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useId, useMemo, useRef, useState, type FormEvent } from 'react'
import { normalizeThreadName } from '@/features/thread/thread-name'
import { useAccount } from '@/features/account/account-context'
import { HostDirectoryField } from '@/features/chat-space/HostDirectoryField'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { ApiError, apiErrorDetail, request } from '@/shared/api/client'
import type { ChatSpaceDTO, ChatSpaceForksRequest } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'

export function ForkSessionDialog({ space, sourceSessionId, sourceThreadId, turnEndEntryId, title, placement,
  hasUnsent, onCreated, onClose }: {
  space: ChatSpaceDTO
  sourceSessionId: string
  sourceThreadId: string
  turnEndEntryId: string
  title: string
  placement: { environmentId: string; cwd: string }
  hasUnsent: boolean
  onCreated: (threadId: string, targetSpace: ChatSpaceDTO) => void
  onClose: () => void
}) {
  const { t } = useI18n()
  const inputId = useId()
  const inputRef = useRef<HTMLInputElement>(null)
  const cache = useQueryClient()
  const { user } = useAccount()
  const [name, setName] = useState(title)
  const [targetSpaceId, setTargetSpaceId] = useState(space.id)
  const [environmentId, setEnvironmentId] = useState(placement.environmentId)
  const [cwd, setCwd] = useState(placement.cwd)
  const [continueWithoutDraft, setContinueWithoutDraft] = useState(false)
  const [frozen, setFrozen] = useState<{ body: ChatSpaceForksRequest; key: string; targetSpace: ChatSpaceDTO }>()
  const normalizedTitle = normalizeThreadName(name)
  const spaces = useQuery({
    queryKey: chatSpaceKeys.spaces(user?.id ?? ''),
    queryFn: ({ signal }) => request('GET /api/chat-spaces', {}, { signal }),
  })
  const targetSpaces = useMemo(() => {
    const active = (spaces.data ?? []).filter(item => item.archivedAt == null)
    if (!active.some(item => item.id === space.id)) active.unshift(space)
    return active
  }, [space, spaces.data])
  const targetSpace = targetSpaces.find(item => item.id === targetSpaceId)
  const environments = useQuery({
    queryKey: [...chatSpaceKeys.space(targetSpaceId), 'environments'],
    queryFn: ({ signal }) => request('GET /api/chat-spaces/{spaceId}/environments', { path: { spaceId: targetSpaceId } }, { signal }),
  })
  const readyEnvironments = useMemo(() => (environments.data ?? []).filter(item => item.ready), [environments.data])
  const inheritedEnvironmentOffline = environmentId === placement.environmentId
    && environments.data?.some(item => item.id === placement.environmentId && !item.ready) === true
  const mutation = useMutation({
    mutationFn: ({ body, key, targetSpace: selectedSpace }: { body: ChatSpaceForksRequest; key: string; targetSpace: ChatSpaceDTO }) => request(
      'POST /api/chat-spaces/{spaceId}/forks', { path: { spaceId: selectedSpace.id }, body }, { idempotencyKey: key },
    ),
    retry: false,
    onSuccess: (_result, variables) => { void cache.invalidateQueries({ queryKey: chatSpaceKeys.tree(variables.targetSpace.id) }) },
    onError: failure => {
      if (failure instanceof ApiError && failure.status != null && failure.status >= 400 && failure.status < 500) {
        setFrozen(undefined)
      }
    },
  })
  useEffect(() => { inputRef.current?.select() }, [])
  useEffect(() => {
    if (targetSpaceId !== space.id && !environmentId && readyEnvironments[0]) {
      setEnvironmentId(readyEnvironments[0].id)
    }
  }, [environmentId, readyEnvironments, space.id, targetSpaceId])

  const error = frozen && !mutation.isPending ? t('chatSpace.createOutcomeUnknown')
    : mutation.error ? apiErrorDetail(mutation.error) ?? mutation.error.message
      : null
  const needsDraftConfirmation = hasUnsent && targetSpaceId === space.id
  const absoluteCwd = /^(\/|[A-Za-z]:[\\/]|[\\/]{2}[^\\/])/.test(cwd.trim())
  const canCreate = targetSpace != null && normalizedTitle != null && (!needsDraftConfirmation || continueWithoutDraft)
    && absoluteCwd && readyEnvironments.some(item => item.id === environmentId)
  const disabled = mutation.isPending || frozen != null

  function changeTargetSpace(id: string) {
    if (id === targetSpaceId) return
    setTargetSpaceId(id)
    setEnvironmentId(id === space.id ? placement.environmentId : '')
    setCwd(id === space.id ? placement.cwd : '')
    setContinueWithoutDraft(false)
    mutation.reset()
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (mutation.isPending) return
    const attempt = frozen ?? (canCreate && normalizedTitle && targetSpace ? {
      body: {
        sourceSessionId, sourceThreadId, turnEndEntryId, title: normalizedTitle,
        environmentId, cwd,
      },
      key: createUuid(),
      targetSpace,
    } : undefined)
    if (!attempt) return
    setFrozen(attempt)
    mutation.mutate(attempt, { onSuccess: ({ threadId }, variables) => onCreated(threadId, variables.targetSpace) })
  }

  const spaceOptions = targetSpaces.map(item => ({ value: item.id, label: item.title }))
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
        <FieldLabel required htmlFor={`${inputId}-space`}>{t('ai.runtime.branch.forkSpace')}</FieldLabel>
        <Select id={`${inputId}-space`} aria-label={t('ai.runtime.branch.forkSpace')} value={targetSpaceId}
          options={spaceOptions} disabled={disabled || spaces.isError} placeholder={t('chatSpace.loading')}
          onChange={changeTargetSpace} />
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
        <HostDirectoryField key={targetSpaceId + ':' + environmentId} id={`${inputId}-cwd`} label={t('ai.runtime.branch.forkCwd')}
          spaceId={targetSpaceId} environmentId={readyEnvironments.find(item => item.id === environmentId)?.id}
          value={cwd} disabled={disabled || environments.isError} onChange={setCwd} />
      </div>
      <p className="chat-space-space-hint">{t('ai.runtime.branch.yoloStartsOff')}</p>
      {needsDraftConfirmation && <Checkbox checked={continueWithoutDraft} onChange={setContinueWithoutDraft}
        disabled={disabled} label={t('ai.runtime.branch.continueWithoutDraft')} />}
      {spaces.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
      {environments.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
      {error && <FieldError id={`${inputId}-error`} role="alert">{error}</FieldError>}
      <div className="turn-cut-actions">
        <Button type="button" variant="secondary" onClick={onClose} disabled={mutation.isPending}>{t('shared.cancel')}</Button>
        <Button type="submit" disabled={!frozen && (!canCreate || spaces.isPending || environments.isPending || spaces.isError || environments.isError)} loading={mutation.isPending}>
          {t(frozen ? 'chatSpace.retryCreation' : 'ai.runtime.branch.create')}
        </Button>
      </div>
    </form>
  </Dialog>
}
