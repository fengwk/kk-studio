import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { GitMerge } from 'lucide-react'
import { useCallback, useId, useMemo, useState, useSyncExternalStore, type FormEvent } from 'react'
import {
  applyThreadMergeReceipt,
  chatSpaceKeys,
  initialThreadMergeDraft,
  threadMergeMutationOptions,
  threadMergeQuery,
  type ThreadMergeDraftState,
  type ThreadMergeStartVariables,
} from '@/features/chat-space/queries'
import { apiErrorDetail, isConflictError, isDefiniteWriteFailure, request } from '@/shared/api/client'
import type {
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

export const MERGE_INSTRUCTIONS_MAX = 8192

const STATUS_LABEL_KEY: Record<ChatSpaceMergeStatus, TranslationKey> = {
  PREPARING: 'chatSpace.mergeStatus.PREPARING',
  EXECUTING: 'chatSpace.mergeStatus.EXECUTING',
  COMPLETED: 'chatSpace.mergeStatus.COMPLETED',
  STOPPED: 'chatSpace.mergeStatus.STOPPED',
  FAILED: 'chatSpace.mergeStatus.FAILED',
}

type MergeAttemptVariables = ThreadMergeStartVariables & { retrying: boolean }

function displayThreadTitle(threads: readonly { id: string; title: string }[], threadId: string): string {
  const title = threads.find(item => item.id === threadId)?.title.trim()
  return title || threadId
}

function useThreadMergeDraft(spaceId: string, targetThreadId: string) {
  const queryClient = useQueryClient()
  const draftKey = useMemo(() => chatSpaceKeys.threadMergeDraft(spaceId, targetThreadId), [spaceId, targetThreadId])
  const fallback = useMemo(() => initialThreadMergeDraft(targetThreadId), [targetThreadId])
  const draft = useSyncExternalStore(
    useCallback((onStoreChange: () => void) => queryClient.getQueryCache().subscribe(onStoreChange), [queryClient]),
    useCallback(() => {
      const cached = queryClient.getQueryData<ThreadMergeDraftState>(draftKey)
      return cached && cached.targetThreadId === targetThreadId ? cached : fallback
    }, [draftKey, fallback, queryClient, targetThreadId]),
  )
  const updateDraft = (updater: (current: ThreadMergeDraftState) => ThreadMergeDraftState) => {
    // The space route owns this cache. Keep drafts and pending keys until that route closes.
    const draftQuery = queryClient.getQueryCache().build<ThreadMergeDraftState>(queryClient, {
      queryKey: draftKey, gcTime: Infinity,
    })
    queryClient.setQueryData(draftKey, updater(draftQuery.state.data ?? fallback))
  }
  return { draft, updateDraft }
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
  const { draft } = useThreadMergeDraft(spaceId, targetThreadId)
  const active = merge?.active ?? null
  const last = merge?.last ?? null
  const candidates = threads.filter(item => item.id !== targetThreadId)

  const body = active ? (
    <section className="thread-merge-panel" role="status" aria-label={t('chatSpace.mergeActiveLabel')}>
      <div className="thread-merge-summary">
        <strong><GitMerge size={14} aria-hidden="true" /> {displayThreadTitle(threads, active.sourceThreadId)} → {displayThreadTitle(threads, active.targetThreadId)}</strong>
        <span>{t('chatSpace.mergeActiveLabel')} · {t(STATUS_LABEL_KEY[active.status])}</span>
      </div>
      <span className="thread-merge-hint">{t('chatSpace.mergeActiveLockHint')}</span>
    </section>
  ) : workspaceMode === 'MANAGED' && (candidates.length > 0 || draft.attempt != null) ? (
    <div className="thread-merge-panel">
      <div className="thread-merge-bar">
        {last && <span className="thread-merge-last">
          <span>{displayThreadTitle(threads, last.sourceThreadId)} → {displayThreadTitle(threads, last.targetThreadId)} · {t(STATUS_LABEL_KEY[last.status])}</span>
          {last.reason && <code className="thread-merge-reason">{last.reason}</code>}
          <span className="thread-merge-hint">{t('chatSpace.mergeResultHint')}</span>
        </span>}
        {draft.attempt && <span className="thread-merge-hint">{t('chatSpace.mergePendingSaved')}</span>}
        {mergeError && <span className="thread-merge-last" role="status">
          <span>{t('chatSpace.mergeStatusUnavailable')}</span>
          <Button type="button" variant="secondary" size="compact" onClick={onRefreshMerge}>{t('shared.conflict.retry')}</Button>
        </span>}
        <Button type="button" variant="secondary" size="compact" disabled={!canMerge}
          onClick={() => setDialogOpen(true)}>
          <GitMerge size={14} aria-hidden="true" /> {t('chatSpace.mergeAction')}
        </Button>
      </div>
    </div>
  ) : null

  return <>
    {body}
    {dialogOpen && workspaceMode === 'MANAGED' && <ThreadMergeDialog
      key={targetThreadId}
      spaceId={spaceId}
      targetThreadId={targetThreadId}
      targetTitle={targetTitle}
      targetAgentName={targetAgentName}
      targetHeadEntryId={targetHeadEntryId}
      candidates={candidates}
      canMerge={canMerge && !active}
      activeMerge={active}
      last={last}
      onClose={() => setDialogOpen(false)}
      onRefreshMerge={onRefreshMerge}
    />}
  </>
}

function ThreadMergeDialog({
  spaceId,
  targetThreadId,
  targetTitle,
  targetAgentName,
  targetHeadEntryId,
  candidates,
  canMerge,
  activeMerge,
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
  canMerge: boolean
  activeMerge: ChatSpaceMergeDTO | null
  last?: ChatSpaceMergeDTO | null
  onClose: () => void
  onRefreshMerge: () => void
}) {
  const { t } = useI18n()
  const inputId = useId()
  const queryClient = useQueryClient()
  const { draft, updateDraft } = useThreadMergeDraft(spaceId, targetThreadId)
  const [checkingRetry, setCheckingRetry] = useState(false)
  const [occupiedNotice, setOccupiedNotice] = useState(false)
  const [retryCheckFailed, setRetryCheckFailed] = useState(false)

  // A removed source never falls back to another thread silently; the user must re-confirm.
  const [initialSourceId] = useState(() => draft.sourceThreadId || candidates[0]?.id || '')
  const selectedSourceId = draft.sourceThreadId || initialSourceId
  const sourceInSession = candidates.some(item => item.id === selectedSourceId)
  const activeSourceId = sourceInSession ? selectedSourceId : ''
  const attempt = draft.attempt

  const sourceSnapshot = useQuery({
    queryKey: ['chat-space-thread-merge-head', spaceId, activeSourceId] as const,
    queryFn: ({ signal }) => request('GET /api/harness/threads/{threadId}', {
      path: { threadId: activeSourceId },
    }, { signal }),
    enabled: Boolean(activeSourceId) && attempt == null,
    retry: false,
    refetchOnMount: 'always',
  })

  const mutation = useMutation<ChatSpaceMergeDTO, Error, MergeAttemptVariables>({
    ...threadMergeMutationOptions(),
    onSuccess: (merge, variables) => {
      updateDraft(current => current.attempt?.key === variables.idempotencyKey ? { ...current, attempt: null } : current)
      applyThreadMergeReceipt(queryClient, spaceId, merge)
      onClose()
    },
    onError: (error, variables) => {
      if (isDefiniteWriteFailure(error, variables.retrying)) {
        updateDraft(current => current.attempt?.key === variables.idempotencyKey ? { ...current, attempt: null } : current)
      }
      onRefreshMerge()
      if (isConflictError(error)) void sourceSnapshot.refetch()
    },
  })

  const inputsLocked = mutation.isPending || attempt != null
  // Only a snapshot of the currently selected source is valid; stale or failed snapshots cannot submit.
  const sourceHeadEntryId = activeSourceId && sourceSnapshot.isSuccess && !sourceSnapshot.isError && sourceSnapshot.data?.thread.threadId === activeSourceId
    ? sourceSnapshot.data.thread.headEntryId
    : undefined
  const trimmedInstructions = draft.instructions.trim()
  const tooLong = draft.instructions.length > MERGE_INSTRUCTIONS_MAX
  const canReplay = canMerge && !mutation.isPending && !checkingRetry
  const canSubmit = canReplay && sourceInSession && Boolean(sourceHeadEntryId && targetHeadEntryId)
    && trimmedInstructions.length > 0 && !tooLong

  function mutate(attemptToSend: NonNullable<ThreadMergeDraftState['attempt']>, retrying: boolean) {
    setOccupiedNotice(false)
    setRetryCheckFailed(false)
    mutation.mutate({
      spaceId,
      threadId: targetThreadId,
      body: attemptToSend.body,
      idempotencyKey: attemptToSend.key,
      retrying,
    })
  }

  async function retryUnconfirmed(currentAttempt: NonNullable<ThreadMergeDraftState['attempt']>) {
    if (!canReplay) return
    setCheckingRetry(true)
    setOccupiedNotice(false)
    setRetryCheckFailed(false)
    try {
      // GET only shows current occupancy. It never proves which request produced a Merge record.
      const checked = await queryClient.fetchQuery({ ...threadMergeQuery(spaceId, targetThreadId), staleTime: 0 })
      if (checked.active) {
        setOccupiedNotice(true)
        return
      }
      // Only an explicit POST replay with the original key and body can prove the result.
      mutate(currentAttempt, true)
    } catch {
      setRetryCheckFailed(true)
    } finally {
      setCheckingRetry(false)
    }
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (mutation.isPending || checkingRetry) return
    if (attempt) {
      void retryUnconfirmed(attempt)
      return
    }
    if (!canSubmit || !sourceHeadEntryId || !targetHeadEntryId || !activeSourceId) return
    const body = {
      sourceThreadId: activeSourceId,
      sourceHeadEntryId,
      targetHeadEntryId,
      instructions: trimmedInstructions,
    }
    const nextAttempt = { body, key: createUuid() }
    updateDraft(current => ({
      ...current,
      sourceThreadId: activeSourceId,
      instructions: body.instructions,
      attempt: nextAttempt,
    }))
    mutate(nextAttempt, false)
  }

  const shownSourceHead = attempt?.body.sourceHeadEntryId ?? sourceHeadEntryId
  const shownTargetHead = attempt?.body.targetHeadEntryId ?? targetHeadEntryId
  const sourceLabel = displayThreadTitle(candidates, attempt?.body.sourceThreadId ?? activeSourceId)
  const repeatedSource = last?.sourceThreadId === activeSourceId && last.targetThreadId === targetThreadId
  const errorText = attempt
    ? t('chatSpace.mergeOutcomeUnknown')
    : mutation.isError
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
        <Select id={`${inputId}-source`} aria-label={t('chatSpace.mergeSource')} value={activeSourceId}
          options={candidates.map(item => ({ value: item.id, label: item.title.trim() || item.id }))}
          placeholder={t('chatSpace.mergeChooseSource')} disabled={inputsLocked}
          onChange={value => {
            updateDraft(current => ({ ...current, sourceThreadId: value }))
            if (mutation.isError && !attempt) mutation.reset()
          }} />
      </div>
      <div className="turn-cut-field">
        <FieldLabel>{t('chatSpace.mergeTarget')}</FieldLabel>
        <p className="thread-merge-target">{targetTitle}{targetAgentName ? ` · ${targetAgentName}` : ''}</p>
      </div>
      <div className="thread-merge-cuts">
        <div className="turn-cut-field">
          <FieldLabel required>{t('chatSpace.mergeSourceHead')}</FieldLabel>
          {!attempt && activeSourceId && sourceSnapshot.isFetching && <span className="chat-space-space-hint">{t('chatSpace.loading')}</span>}
          {shownSourceHead && <code className="thread-merge-head" title={shownSourceHead}>{shownSourceHead}</code>}
          {!attempt && (sourceSnapshot.isError || !sourceInSession) && <div role="alert" className="thread-merge-source-error">
            <span>{t('chatSpace.mergeSourceHeadUnavailable')}</span>
            {sourceInSession && <Button type="button" variant="secondary" size="compact" disabled={mutation.isPending}
              onClick={() => void sourceSnapshot.refetch()}>{t('shared.conflict.retry')}</Button>}
          </div>}
        </div>
        <div className="turn-cut-field">
          <FieldLabel required>{t('chatSpace.mergeTargetHead')}</FieldLabel>
          {shownTargetHead && <code className="thread-merge-head" title={shownTargetHead}>{shownTargetHead}</code>}
        </div>
      </div>
      {repeatedSource && <p className="chat-space-space-hint">{t('chatSpace.mergeRepeatHint')}</p>}
      <div className="turn-cut-field">
        <FieldLabel htmlFor={`${inputId}-instructions`} required>{t('chatSpace.mergeInstructions')}</FieldLabel>
        <TextArea id={`${inputId}-instructions`} rows={4} required value={draft.instructions} disabled={inputsLocked}
          maxLength={MERGE_INSTRUCTIONS_MAX}
          placeholder={t('chatSpace.mergeInstructionsPlaceholder')} invalid={tooLong || (mutation.isError && !attempt)}
          aria-describedby={errorText || tooLong ? `${inputId}-error` : undefined}
          onChange={event => {
            updateDraft(current => ({ ...current, instructions: event.target.value }))
            if (mutation.isError && !attempt) mutation.reset()
          }} />
        <span className="chat-space-space-hint">{draft.instructions.length}/{MERGE_INSTRUCTIONS_MAX}</span>
      </div>
      {tooLong && <FieldError id={`${inputId}-error`} role="alert">{t('chatSpace.mergeInstructionsTooLong')}</FieldError>}
      {errorText && !tooLong && <FieldError id={`${inputId}-error`} role="alert">{errorText}</FieldError>}
      {(occupiedNotice || activeMerge) && <p className="chat-space-space-hint" role="status">{t('chatSpace.mergeOccupiedRetryHint')}</p>}
      {retryCheckFailed && <p className="chat-space-space-hint" role="status">{t('chatSpace.mergeStatusUnavailable')}</p>}
      {attempt && <p className="chat-space-space-hint">{sourceLabel} → {targetTitle}</p>}
      <div className="turn-cut-actions">
        <Button type="button" variant="secondary" onClick={onClose} disabled={mutation.isPending}>{t('shared.cancel')}</Button>
        <Button type="submit" loading={mutation.isPending || checkingRetry} disabled={attempt ? !canReplay : !canSubmit}>
          {t(attempt ? 'chatSpace.mergeRetry' : 'chatSpace.mergeStart')}
        </Button>
      </div>
    </form>
  </Dialog>
}
