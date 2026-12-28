import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { GitMerge } from 'lucide-react'
import { useEffect, useId, useState, type FormEvent } from 'react'
import { getThreadMerge, startThreadMerge } from '@/features/chat-space/chat-space-api'
import { apiErrorDetail, isConflictError, isDefiniteWriteFailure, request } from '@/shared/api/client'
import type {
  ChatSpaceMergeCreateDTO,
  ChatSpaceMergeDTO,
  ChatSpaceMergeStateDTO,
  ChatSpaceMergeStatus,
} from '@/shared/api/generated/contracts'
import { useI18n, type TranslationKey } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextArea } from '@/shared/ui/controls/TextArea'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import {
  MERGE_INSTRUCTIONS_MAX,
  applyThreadMergeReceipt,
  threadMergeKey,
} from './thread-merge'

const STATUS_LABEL_KEY: Record<ChatSpaceMergeStatus, TranslationKey> = {
  PREPARING: 'chatSpace.mergeStatus.PREPARING',
  EXECUTING: 'chatSpace.mergeStatus.EXECUTING',
  COMPLETED: 'chatSpace.mergeStatus.COMPLETED',
  STOPPED: 'chatSpace.mergeStatus.STOPPED',
  FAILED: 'chatSpace.mergeStatus.FAILED',
}

type MergeAttempt = {
  body: ChatSpaceMergeCreateDTO
  key: string
  retrying: boolean
}

function displayThreadTitle(threads: readonly { id: string; title: string }[], threadId: string): string {
  const title = threads.find(item => item.id === threadId)?.title.trim()
  return title || threadId
}

export function ThreadMergePanel({
  spaceId,
  targetThreadId,
  targetTitle,
  targetAgentName,
  targetHeadEntryId,
  threads,
  workspaceMode,
  canMerge,
  merge,
  mergeError = false,
  onRefreshMerge,
}: {
  spaceId: string
  targetThreadId: string
  targetTitle: string
  targetAgentName?: string | null
  targetHeadEntryId?: string
  threads: readonly { id: string; title: string }[]
  workspaceMode?: 'MANAGED' | 'EXISTING'
  canMerge: boolean
  merge?: ChatSpaceMergeStateDTO
  mergeError?: boolean
  onRefreshMerge: () => void
}) {
  const { t } = useI18n()
  const [dialogOpen, setDialogOpen] = useState(false)
  const active = merge?.active ?? null
  const last = merge?.last ?? null
  const candidates = threads.filter(item => item.id !== targetThreadId)

  useEffect(() => {
    if (active) setDialogOpen(false)
  }, [active])

  if (active) {
    return <section className="thread-merge-panel" role="status" aria-label={t('chatSpace.mergeActiveLabel')}>
      <div className="thread-merge-summary">
        <strong><GitMerge size={14} aria-hidden="true" /> {displayThreadTitle(threads, active.sourceThreadId)} → {displayThreadTitle(threads, active.targetThreadId)}</strong>
        <span>{t('chatSpace.mergeActiveLabel')} · {t(STATUS_LABEL_KEY[active.status])}</span>
      </div>
      <span className="thread-merge-hint">{t('chatSpace.mergeActiveLockHint')}</span>
    </section>
  }

  if (workspaceMode !== 'MANAGED' || candidates.length === 0) return null

  return <div className="thread-merge-panel">
    <div className="thread-merge-bar">
      {last && <span className="thread-merge-last">
        <span>{displayThreadTitle(threads, last.sourceThreadId)} → {displayThreadTitle(threads, last.targetThreadId)} · {t(STATUS_LABEL_KEY[last.status])}</span>
        {last.reason && <code className="thread-merge-reason">{last.reason}</code>}
        <span className="thread-merge-hint">{t('chatSpace.mergeResultHint')}</span>
      </span>}
      {mergeError
        ? <span className="thread-merge-last" role="status">
            <span>{t('chatSpace.mergeStatusUnavailable')}</span>
            <Button type="button" variant="secondary" size="compact" onClick={onRefreshMerge}>{t('shared.conflict.retry')}</Button>
          </span>
        : null}
      <Button type="button" variant="secondary" size="compact" disabled={!canMerge}
        onClick={() => setDialogOpen(true)}>
        <GitMerge size={14} aria-hidden="true" /> {t('chatSpace.mergeAction')}
      </Button>
    </div>
    {dialogOpen && <ThreadMergeDialog
      spaceId={spaceId}
      targetThreadId={targetThreadId}
      targetTitle={targetTitle}
      targetAgentName={targetAgentName}
      targetHeadEntryId={targetHeadEntryId}
      candidates={candidates}
      last={last}
      onClose={() => setDialogOpen(false)}
      onRefreshMerge={onRefreshMerge}
    />}
  </div>
}

function ThreadMergeDialog({
  spaceId,
  targetThreadId,
  targetTitle,
  targetAgentName,
  targetHeadEntryId,
  candidates,
  last,
  onClose,
  onRefreshMerge,
}: {
  spaceId: string
  targetThreadId: string
  targetTitle: string
  targetAgentName?: string | null
  targetHeadEntryId?: string
  candidates: readonly { id: string; title: string }[]
  last?: ChatSpaceMergeDTO | null
  onClose: () => void
  onRefreshMerge: () => void
}) {
  const { t } = useI18n()
  const inputId = useId()
  const queryClient = useQueryClient()
  const [sourceThreadId, setSourceThreadId] = useState(candidates[0]?.id ?? '')
  const [instructions, setInstructions] = useState('')

  const sourceSnapshot = useQuery({
    queryKey: ['chat-space-thread-merge-head', spaceId, sourceThreadId] as const,
    queryFn: ({ signal }) => request('GET /api/harness/threads/{threadId}', {
      path: { threadId: sourceThreadId },
    }, { signal }),
    enabled: Boolean(sourceThreadId),
    retry: false,
    refetchOnMount: 'always',
  })
  const sourceHeadEntryId = sourceSnapshot.data?.thread.headEntryId

  const mutation = useMutation({
    mutationFn: async (attempt: MergeAttempt): Promise<ChatSpaceMergeDTO> => {
      if (attempt.retrying) {
        const checked = await getThreadMerge(spaceId, targetThreadId)
        queryClient.setQueryData<ChatSpaceMergeStateDTO>(threadMergeKey(spaceId, targetThreadId), checked)
        if (checked.active) return checked.active
      }
      return startThreadMerge(spaceId, targetThreadId, attempt.body, attempt.key)
    },
    retry: false,
    onSuccess: merge => {
      applyThreadMergeReceipt(queryClient, spaceId, merge)
      onClose()
    },
    onError: error => {
      onRefreshMerge()
      if (isConflictError(error)) void sourceSnapshot.refetch()
    },
  })

  const frozen = mutation.isError && mutation.variables && !isDefiniteWriteFailure(mutation.error, mutation.variables.retrying)
    ? mutation.variables
    : undefined
  const disabled = mutation.isPending || frozen != null
  const trimmedInstructions = instructions.trim()
  const tooLong = instructions.length > MERGE_INSTRUCTIONS_MAX
  const canSubmit = Boolean(sourceThreadId && sourceHeadEntryId && targetHeadEntryId)
    && trimmedInstructions.length > 0 && !tooLong && !mutation.isPending

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (mutation.isPending) return
    if (frozen) {
      mutation.mutate({ ...frozen, retrying: true })
      return
    }
    if (!canSubmit || !sourceHeadEntryId || !targetHeadEntryId) return
    mutation.mutate({
      retrying: false,
      key: createUuid(),
      body: {
        sourceThreadId,
        sourceHeadEntryId,
        targetHeadEntryId,
        instructions: trimmedInstructions,
      },
    })
  }

  const sourceLabel = displayThreadTitle(candidates, sourceThreadId)
  const repeatedSource = last?.sourceThreadId === sourceThreadId && last.targetThreadId === targetThreadId
  const errorText = frozen
    ? t('chatSpace.mergeOutcomeUnknown')
    : mutation.error
      ? (isConflictError(mutation.error)
          ? t('chatSpace.mergeConflict')
          : apiErrorDetail(mutation.error) ?? mutation.error.message)
      : null

  return <Dialog title={t('chatSpace.mergeTitle', { target: targetTitle })} onClose={onClose}
    pending={mutation.isPending} initialFocusSelector="textarea">
    <form className="modal-body turn-cut-form" onSubmit={submit}>
      <p className="chat-space-space-hint">{t('chatSpace.mergeDirectionHint')}</p>
      <div className="turn-cut-field">
        <FieldLabel htmlFor={`${inputId}-source`} required>{t('chatSpace.mergeSource')}</FieldLabel>
        <Select id={`${inputId}-source`} aria-label={t('chatSpace.mergeSource')} value={sourceThreadId}
          options={candidates.map(item => ({ value: item.id, label: item.title.trim() || item.id }))}
          placeholder={t('chatSpace.mergeChooseSource')} disabled={disabled}
          onChange={value => {
            setSourceThreadId(value)
            if (mutation.isError && !frozen) mutation.reset()
          }} />
      </div>
      <div className="turn-cut-field">
        <FieldLabel>{t('chatSpace.mergeTarget')}</FieldLabel>
        <p className="thread-merge-target">{targetTitle}{targetAgentName ? ` · ${targetAgentName}` : ''}</p>
      </div>
      <div className="thread-merge-cuts">
        <div className="turn-cut-field">
          <FieldLabel required>{t('chatSpace.mergeSourceHead')}</FieldLabel>
          {sourceSnapshot.isPending && <span className="chat-space-space-hint">{t('chatSpace.loading')}</span>}
          {sourceHeadEntryId && <code className="thread-merge-head" title={sourceHeadEntryId}>{sourceHeadEntryId}</code>}
          {sourceSnapshot.isError && <div role="alert" className="thread-merge-source-error">
            <span>{t('chatSpace.mergeSourceHeadUnavailable')}</span>
            <Button type="button" variant="secondary" size="compact" disabled={disabled}
              onClick={() => void sourceSnapshot.refetch()}>{t('shared.conflict.retry')}</Button>
          </div>}
        </div>
        <div className="turn-cut-field">
          <FieldLabel required>{t('chatSpace.mergeTargetHead')}</FieldLabel>
          {targetHeadEntryId && <code className="thread-merge-head" title={targetHeadEntryId}>{targetHeadEntryId}</code>}
        </div>
      </div>
      {repeatedSource && <p className="chat-space-space-hint">{t('chatSpace.mergeRepeatHint')}</p>}
      <div className="turn-cut-field">
        <FieldLabel htmlFor={`${inputId}-instructions`} required>{t('chatSpace.mergeInstructions')}</FieldLabel>
        <TextArea id={`${inputId}-instructions`} rows={4} required value={instructions} disabled={disabled}
          maxLength={MERGE_INSTRUCTIONS_MAX}
          placeholder={t('chatSpace.mergeInstructionsPlaceholder')} invalid={tooLong || (mutation.isError && !frozen)}
          aria-describedby={errorText || tooLong ? `${inputId}-error` : undefined}
          onChange={event => {
            setInstructions(event.target.value)
            if (mutation.isError && !frozen) mutation.reset()
          }} />
        <span className="chat-space-space-hint">{instructions.length}/{MERGE_INSTRUCTIONS_MAX}</span>
      </div>
      {tooLong && <FieldError id={`${inputId}-error`} role="alert">{t('chatSpace.mergeInstructionsTooLong')}</FieldError>}
      {errorText && !tooLong && <FieldError id={`${inputId}-error`} role="alert">{errorText}</FieldError>}
      {frozen && <p className="chat-space-space-hint">{frozen.body.sourceThreadId === sourceThreadId ? sourceLabel : displayThreadTitle(candidates, frozen.body.sourceThreadId)} → {targetTitle}</p>}
      <div className="turn-cut-actions">
        <Button type="button" variant="secondary" onClick={onClose} disabled={mutation.isPending}>{t('shared.cancel')}</Button>
        <Button type="submit" loading={mutation.isPending} disabled={!frozen && !canSubmit}>
          {t(frozen ? 'chatSpace.mergeRetry' : 'chatSpace.mergeStart')}
        </Button>
      </div>
    </form>
  </Dialog>
}
