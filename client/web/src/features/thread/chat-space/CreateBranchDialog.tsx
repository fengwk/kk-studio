import { useMutation, useQuery } from '@tanstack/react-query'
import type { SelectOption } from '@/shared/lib/select-option'
import { useEffect, useId, useRef, useState } from 'react'
import { normalizeThreadName } from '@/features/thread/thread-name'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { apiErrorDetail, isConflictReason, isDefiniteWriteFailure, request } from '@/shared/api/client'
import type { ChatSpaceBranchCreateDTO, WorkspaceMode } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextArea } from '@/shared/ui/controls/TextArea'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'

export type BranchCut = { expectedHeadEntryId: string } | { turnEndEntryId: string }

type BranchAttempt = {
  path: { spaceId: string; sourceId: string }
  retrying: boolean
  body: ChatSpaceBranchCreateDTO
  key: string
  contextKey: string
}

export function CreateBranchDialog({
  spaceId,
  sourceThreadId,
  cut,
  title: initialTitle,
  agentOptions,
  agentId: initialAgentId,
  workspaceMode,
  environmentId,
  onCreated,
  onClose,
}: {
  spaceId: string
  sourceThreadId: string
  cut: BranchCut
  title: string
  agentOptions: SelectOption[]
  agentId?: string
  workspaceMode?: WorkspaceMode
  environmentId?: string
  onCreated(threadId: string): void
  onClose(): void
}) {
  const { t } = useI18n()
  const inputId = useId()
  const nameRef = useRef<HTMLInputElement>(null)
  const [name, setName] = useState(initialTitle)
  const [selectedAgentId, setSelectedAgentId] = useState(initialAgentId ?? '')
  const [firstMessage, setFirstMessage] = useState('')
  const [confirmedContext, setConfirmedContext] = useState<string>()
  const normalizedTitle = normalizeThreadName(name)
  const turnEndEntryId = 'turnEndEntryId' in cut ? cut.turnEndEntryId : undefined
  const cutKind = turnEndEntryId !== undefined ? 'turnEnd' : 'head'
  const cutValue = turnEndEntryId ?? ('expectedHeadEntryId' in cut ? cut.expectedHeadEntryId : '')
  // Current-file override is only ever offered for an explicit MANAGED historical cut.
  const allowCurrentFiles = Boolean(turnEndEntryId && workspaceMode === 'MANAGED')
  const contextKey = JSON.stringify([spaceId, environmentId ?? '', sourceThreadId, workspaceMode ?? '', cutKind, cutValue])
  const currentFilesConfirmed = confirmedContext === contextKey
  const [previousContextKey, setPreviousContextKey] = useState(contextKey)
  if (previousContextKey !== contextKey) {
    // Synchronous render-time reset: leaving context consumes the grant (A→B→A cannot revive it).
    setPreviousContextKey(contextKey)
    setConfirmedContext(undefined)
  }

  useEffect(() => {
    nameRef.current?.select()
  }, [])

  const checkpoint = useQuery({
    queryKey: chatSpaceKeys.workspaceCheckpoint(spaceId, sourceThreadId, turnEndEntryId ?? ''),
    enabled: allowCurrentFiles,
    retry: false,
    queryFn: ({ signal }) => request('GET /api/chat-spaces/{spaceId}/threads/{threadId}/workspace/checkpoints/{turnEndEntryId}', {
      path: { spaceId, threadId: sourceThreadId, turnEndEntryId: turnEndEntryId! },
    }, { signal }),
  })

  const create = useMutation({
    mutationFn: ({ path, body, key }: BranchAttempt) => request(
      'POST /api/chat-spaces/{spaceId}/threads/{sourceId}/branches',
      { path, body },
      { idempotencyKey: key },
    ),
    retry: false,
    onSuccess: ({ threadId }) => onCreated(threadId),
  })
  const attempt = create.variables
  const errorMatchesContext = attempt?.contextKey === contextKey
  const missingVersionError = allowCurrentFiles && errorMatchesContext && isConflictReason(create.error, 'WORKSPACE_COMMIT_UNAVAILABLE')
  const checkpointMissing = Boolean(allowCurrentFiles && checkpoint.isSuccess && checkpoint.data.commit == null)
  const missingVersion = missingVersionError || checkpointMissing
  const waitingCheckpoint = allowCurrentFiles && checkpoint.isPending
  const canCreate = normalizedTitle != null && selectedAgentId.length > 0 && firstMessage.trim().length > 0
    && !waitingCheckpoint && (!missingVersion || currentFilesConfirmed)

  const frozen = create.isError && !isDefiniteWriteFailure(create.error, create.variables.retrying)
    ? create.variables : undefined
  const knownConflict = isConflictReason(create.error, 'THREAD_NAME_CONFLICT')
  const error = frozen
    ? t('chatSpace.createOutcomeUnknown')
    : missingVersionError
      ? null
      : knownConflict
        ? t('ai.runtime.branch.nameConflict')
        : create.error ? apiErrorDetail(create.error) ?? create.error.message : null
  const disabled = create.isPending || frozen != null

  function clearRejectedError() {
    if (create.isError && !frozen && !missingVersionError) {
      create.reset()
    }
  }

  function submit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (create.isPending) return

    if (frozen) {
      create.mutate({ ...frozen, retrying: true })
      return
    }
    if (!canCreate || normalizedTitle == null) return

    create.mutate({
      path: { spaceId, sourceId: sourceThreadId },
      retrying: false,
      body: {
        title: normalizedTitle,
        ...cut,
        agentId: selectedAgentId,
        contents: [{ type: 'TEXT', text: firstMessage.trim() }],
        useCurrentFiles: Boolean(allowCurrentFiles && missingVersion && currentFilesConfirmed),
      },
      key: createUuid(),
      contextKey,
    })
  }

  return <Dialog title={t('ai.runtime.branch.createBranch')}
    onClose={onClose} pending={create.isPending} initialFocusSelector="input">
    <form className="modal-body turn-cut-form" onSubmit={submit}>
      <div className="turn-cut-field">
        <FieldLabel htmlFor={`${inputId}-name`} required>{t('ai.runtime.branch.branchName')}</FieldLabel>
        <TextInput ref={nameRef} id={`${inputId}-name`} value={name} required disabled={disabled}
          aria-invalid={error != null} aria-describedby={error ? `${inputId}-error` : undefined}
          onChange={(event) => {
            setName(event.target.value)
            clearRejectedError()
          }} />
      </div>
      <div className="turn-cut-field">
        <FieldLabel htmlFor={`${inputId}-agent`} required>{t('ai.runtime.draft.agent')}</FieldLabel>
        <Select id={`${inputId}-agent`} aria-label={t('ai.runtime.draft.agent')} value={selectedAgentId} options={agentOptions}
          onChange={(value) => {
            setSelectedAgentId(value)
            clearRejectedError()
          }} disabled={disabled || agentOptions.length === 0} required
          placeholder={t('ai.runtime.draft.selectAgent')} aria-invalid={error != null}
          aria-describedby={error ? `${inputId}-error` : undefined} />
      </div>
      <div className="turn-cut-field">
        <FieldLabel htmlFor={`${inputId}-message`} required>{t('ai.runtime.branch.firstMessage')}</FieldLabel>
        <TextArea id={`${inputId}-message`} value={firstMessage} required rows={4} disabled={disabled}
          aria-invalid={error != null} aria-describedby={error ? `${inputId}-error` : undefined}
          onChange={(event) => {
            setFirstMessage(event.target.value)
            clearRejectedError()
          }} />
        <p className="chat-space-space-hint">{t('ai.runtime.branch.yoloStartsOff')}</p>
      </div>
      {workspaceMode === 'EXISTING' && <p className="chat-space-space-hint">{t('chatSpace.branchSharedFiles')}</p>}
      {missingVersion && <div className="turn-cut-field">
        <p className="chat-space-space-hint" role="status">{t('chatSpace.branchMissingVersion')}</p>
        <Checkbox checked={currentFilesConfirmed} onChange={checked => setConfirmedContext(checked ? contextKey : undefined)} disabled={disabled}
          label={t('chatSpace.branchUseCurrentFiles')} />
      </div>}
      {checkpoint.isError && !missingVersion && <p className="chat-space-space-hint" role="status">{t('chatSpace.workspaceStatusUnavailable')}</p>}
      {error && <FieldError id={`${inputId}-error`} role="alert">{error}</FieldError>}
      <div className="turn-cut-actions">
        <Button type="button" variant="secondary" onClick={onClose} disabled={create.isPending}>
          {t(missingVersion ? 'chatSpace.branchChooseCheckpoint' : 'shared.cancel')}
        </Button>
        <Button type="submit" disabled={!frozen && !canCreate} loading={create.isPending}>
          {t(frozen ? 'chatSpace.retryCreation' : 'ai.runtime.branch.create')}
        </Button>
      </div>
    </form>
  </Dialog>
}
