import { useMutation, useQuery } from '@tanstack/react-query'
import { useEffect, useId, useMemo, useRef, useState, type FormEvent } from 'react'
import { normalizeThreadName } from '@/features/thread/thread-name'
import { WorkspaceDirectoryFields } from '@/features/space/HostDirectoryField'
import { spaceEnvironmentsQuery, workspaceCapabilityQuery } from '@/features/space/queries'
import { spaceTreeQuery } from '@/features/space/space-tree-query'
import { apiErrorDetail, isDefiniteWriteFailure, request } from '@/shared/api/client'
import type { SpaceDTO, SpaceForksRequest, SpaceTreeDTO, WorkspaceMode } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'

type ForkAttempt = { spaceId: string; body: SpaceForksRequest; key: string }

type FolderItem = SpaceTreeDTO['folders'][number]

function formatFolderOptions(folders: FolderItem[]): { value: string; label: string }[] {
  const byId = new Map(folders.map(folder => [folder.id, folder]))
  const children = new Map<string | null, FolderItem[]>()
  for (const folder of folders) {
    const parentId = folder.parentId && byId.has(folder.parentId) ? folder.parentId : null
    const list = children.get(parentId) ?? []
    list.push(folder)
    children.set(parentId, list)
  }
  const result: { value: string; label: string }[] = []
  function visit(parentId: string | null, prefix: string) {
    const siblings = [...(children.get(parentId) ?? [])].sort((a, b) => a.position - b.position)
    for (const folder of siblings) {
      const label = prefix ? `${prefix} / ${folder.name}` : folder.name
      result.push({ value: folder.id, label })
      visit(folder.id, label)
    }
  }
  visit(null, '')
  return result
}

export function ForkSessionDialog({ space, sourceSessionId, sourceThreadId, turnEndEntryId, title, placement,
  hasUnsent, onCreated, onClose }: {
  space: SpaceDTO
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
  const [name, setName] = useState(title)
  const [folderSelection, setFolderSelection] = useState<string>()
  const [environmentId, setEnvironmentId] = useState(placement.environmentId)
  const [cwd, setCwd] = useState(placement.cwd)
  const [workspaceMode, setWorkspaceMode] = useState<WorkspaceMode>('MANAGED')
  const [continueWithoutDraft, setContinueWithoutDraft] = useState(false)
  const [frozen, setFrozen] = useState<ForkAttempt>()
  const normalizedTitle = normalizeThreadName(name)
  const tree = useQuery(spaceTreeQuery(space.id))
  const sourceFolderId = useMemo(
    () => tree.data?.sessions.find(item => item.id === sourceSessionId)?.folderId ?? '',
    [sourceSessionId, tree.data?.sessions],
  )
  const selectedFolderId = frozen ? frozen.body.folderId ?? '' : folderSelection ?? sourceFolderId
  const groupOptions = useMemo(
    () => [{ value: '', label: t('space.scheduleRoot') }, ...formatFolderOptions(tree.data?.folders ?? [])],
    [t, tree.data?.folders],
  )
  const environments = useQuery(spaceEnvironmentsQuery(space.id))
  const readyEnvironments = useMemo(() => (environments.data ?? []).filter(item => item.status === 'READY'), [environments.data])
  const readyEnvironment = readyEnvironments.find(item => item.id === environmentId)
  const capability = useQuery(workspaceCapabilityQuery(space.id, readyEnvironment ? environmentId : ''))
  const directoryReady = workspaceMode === 'MANAGED'
    ? capability.data?.available === true
    : /^(\/|[A-Za-z]:[\\/]|[\\/]{2}[^\\/])/.test(cwd.trim())
  const inheritedEnvironmentOffline = environmentId === placement.environmentId
    && environments.data?.some(item => item.id === placement.environmentId && item.status !== 'READY') === true
  const mutation = useMutation({
    mutationFn: ({ spaceId, body, key }: ForkAttempt) => request(
      'POST /api/spaces/{spaceId}/forks', { path: { spaceId }, body }, { idempotencyKey: key },
    ),
    retry: false,
  })
  useEffect(() => { inputRef.current?.select() }, [])

  const error = frozen && !mutation.isPending ? t('space.createOutcomeUnknown')
    : mutation.error ? apiErrorDetail(mutation.error) ?? mutation.error.message
      : null
  const canCreate = normalizedTitle != null && (!hasUnsent || continueWithoutDraft)
    && !environments.isError && !environments.isPending && directoryReady && Boolean(readyEnvironment)
  const disabled = mutation.isPending || frozen != null

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (mutation.isPending) return
    const attempt = frozen ?? (canCreate && normalizedTitle ? {
      spaceId: space.id,
      body: {
        sourceSessionId, sourceThreadId, turnEndEntryId, title: normalizedTitle,
        environmentId, workspaceMode,
        ...(workspaceMode === 'EXISTING' ? { cwd } : {}),
        ...(selectedFolderId ? { folderId: selectedFolderId } : {}),
      },
      key: createUuid(),
    } : undefined)
    if (!attempt) return
    setFrozen(attempt)
    mutation.mutate(attempt, {
      onSuccess: ({ threadId }) => onCreated(threadId),
      onError: failure => {
        if (isDefiniteWriteFailure(failure, !!frozen)) setFrozen(undefined)
      },
    })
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
        <FieldLabel htmlFor={`${inputId}-group`}>{t('space.scheduleFolder')}</FieldLabel>
        <Select id={`${inputId}-group`} aria-label={t('space.scheduleFolder')} value={selectedFolderId}
          options={groupOptions} disabled={disabled || tree.isError}
          onChange={setFolderSelection} />
      </div>
      <div className="turn-cut-field">
        <FieldLabel required htmlFor={`${inputId}-environment`}>{t('ai.runtime.branch.forkEnvironment')}</FieldLabel>
        <Select id={`${inputId}-environment`} aria-label={t('ai.runtime.branch.forkEnvironment')} value={environmentId}
          options={environmentOptions} disabled={disabled || environments.isError || environmentOptions.length === 0}
          aria-describedby={inheritedEnvironmentOffline ? `${inputId}-environment-error` : undefined}
          placeholder={t('space.scheduleChooseEnvironment')} onChange={next => { if (next !== environmentId) { setEnvironmentId(next); setCwd('') } }} />
        {inheritedEnvironmentOffline && <FieldError id={`${inputId}-environment-error`} role="alert">
          {t('space.forkInheritedEnvironmentOffline')}{readyEnvironments.length === 0 ? ` ${t('space.sessionNoEnvironment')}` : ''}
        </FieldError>}
      </div>
      <div className="turn-cut-field">
        <WorkspaceDirectoryFields spaceId={space.id} environmentId={environmentId}
          directoryEnvironmentId={readyEnvironment?.id ?? ''} workspaceMode={workspaceMode} cwd={cwd}
          disabled={disabled || environments.isError} onChange={next => {
            setWorkspaceMode(next.workspaceMode)
            setCwd(next.cwd)
          }} />
        {workspaceMode === 'EXISTING' && <p className="space-space-hint">{t('space.forkExistingHint')}</p>}
      </div>
      <p className="space-space-hint">{t('ai.runtime.branch.yoloStartsOff')}</p>
      {hasUnsent && <Checkbox checked={continueWithoutDraft} onChange={setContinueWithoutDraft}
        disabled={disabled} label={t('ai.runtime.branch.continueWithoutDraft')} />}
      {environments.isError && <FieldError role="alert">{t('shared.requestFailed')}</FieldError>}
      {error && <FieldError id={`${inputId}-error`} role="alert">{error}</FieldError>}
      <div className="turn-cut-actions">
        <Button type="button" variant="secondary" onClick={onClose} disabled={mutation.isPending}>{t('shared.cancel')}</Button>
        <Button type="submit" disabled={!frozen && !canCreate} loading={mutation.isPending}>
          {t(frozen ? 'space.retryCreation' : 'ai.runtime.branch.create')}
        </Button>
      </div>
    </form>
  </Dialog>
}
