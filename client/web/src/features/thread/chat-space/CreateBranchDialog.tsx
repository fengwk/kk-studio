import { useMutation, useQueryClient } from '@tanstack/react-query'
import type { SelectOption } from '@/shared/ui/controls/select-option'
import { useEffect, useId, useRef, useState } from 'react'
import { normalizeThreadName } from '@/features/thread/thread-name'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { ApiError, apiErrorDetail, isConflictReason, request } from '@/shared/api/client'
import type { ChatSpaceBranchCreateDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextArea } from '@/shared/ui/controls/TextArea'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'

export type BranchCut = { expectedHeadEntryId: string } | { turnEndEntryId: string }

type BranchAttempt = {
  body: ChatSpaceBranchCreateDTO
  key: string
}

export function CreateBranchDialog({
  spaceId,
  sourceThreadId,
  cut,
  title: initialTitle,
  agentOptions,
  agentId: initialAgentId,
  onCreated,
  onClose,
}: {
  spaceId: string
  sourceThreadId: string
  cut: BranchCut
  title: string
  agentOptions: SelectOption[]
  agentId?: string
  onCreated(threadId: string): void
  onClose(): void
}) {
  const { t } = useI18n()
  const cache = useQueryClient()
  const inputId = useId()
  const nameRef = useRef<HTMLInputElement>(null)
  const [name, setName] = useState(initialTitle)
  const [selectedAgentId, setSelectedAgentId] = useState(initialAgentId ?? '')
  const [firstMessage, setFirstMessage] = useState('')
  const normalizedTitle = normalizeThreadName(name)
  const canCreate = normalizedTitle != null && selectedAgentId.length > 0 && firstMessage.trim().length > 0

  useEffect(() => {
    nameRef.current?.select()
  }, [])

  const create = useMutation({
    mutationFn: ({ body, key }: BranchAttempt) => request(
      'POST /api/chat-spaces/{spaceId}/threads/{sourceId}/branches',
      { path: { spaceId, sourceId: sourceThreadId }, body },
      { idempotencyKey: key },
    ),
    retry: false,
    onSuccess: ({ threadId }) => {
      void cache.invalidateQueries({ queryKey: chatSpaceKeys.tree(spaceId) })
      onCreated(threadId)
    },
  })

  const isFourHundredError = create.error instanceof ApiError
    && create.error.status != null
    && create.error.status >= 400
    && create.error.status < 500
  const frozen = create.isError && !isFourHundredError ? create.variables : undefined
  const knownConflict = isConflictReason(create.error, 'THREAD_NAME_CONFLICT')
  const error = frozen
    ? t('chatSpace.createOutcomeUnknown')
    : knownConflict
      ? t('ai.runtime.branch.nameConflict')
      : create.error ? apiErrorDetail(create.error) ?? create.error.message : null
  const disabled = create.isPending || frozen != null

  function clearRejectedError() {
    if (create.isError && !frozen) {
      create.reset()
    }
  }

  function submit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (create.isPending) return

    if (frozen) {
      create.mutate(frozen)
      return
    }
    if (!canCreate || normalizedTitle == null) return

    create.mutate({
      body: {
        title: normalizedTitle,
        ...cut,
        agentId: selectedAgentId,
        contents: [{ type: 'TEXT', text: firstMessage.trim() }],
      },
      key: createUuid(),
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
      {error && <FieldError id={`${inputId}-error`} role="alert">{error}</FieldError>}
      <div className="turn-cut-actions">
        <Button type="button" variant="secondary" onClick={onClose} disabled={create.isPending}>{t('shared.cancel')}</Button>
        <Button type="submit" disabled={!frozen && !canCreate} loading={create.isPending}>
          {t(frozen ? 'chatSpace.retryCreation' : 'ai.runtime.branch.create')}
        </Button>
      </div>
    </form>
  </Dialog>
}
