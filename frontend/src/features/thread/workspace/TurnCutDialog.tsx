import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useEffect, useId, useRef, useState } from 'react'
import { normalizeThreadName } from '@/features/thread/thread-name'
import { workspaceKeys } from '@/features/workspace/queries'
import { ApiError, apiErrorDetail, isConflictReason, request } from '@/shared/api/client'
import type { TurnCutDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'

export function TurnCutDialog({ kind, initialName, spaceId, sessionId, sourceThreadId, turnEndEntryId, placement, hasUnsent, onCreated, onClose }: {
  kind: 'branch' | 'fork'
  initialName: string
  spaceId: string
  sessionId: string
  sourceThreadId: string
  turnEndEntryId: string
  placement?: { environmentId: string; cwd: string } | null
  hasUnsent: boolean
  onCreated: (threadId: string) => void
  onClose: () => void
}) {
  const { t } = useI18n()
  const inputId = useId()
  const inputRef = useRef<HTMLInputElement>(null)
  const cache = useQueryClient()
  const [name, setName] = useState(initialName)
  const title = normalizeThreadName(name)
  const [continueWithoutDraft, setContinueWithoutDraft] = useState(false)
  const canCreate = title != null && (!hasUnsent || continueWithoutDraft)
    && (kind !== 'fork' || placement != null)
  useEffect(() => {
    inputRef.current?.select()
  }, [])
  const create = useMutation({
    mutationFn: ({ kind, path, body, forkBody, key }: {
      kind: 'branch' | 'fork'
      path: { workspaceId: string; id: string }
      body: TurnCutDTO
      forkBody?: {
        sourceSessionId: string
        sourceThreadId: string
        turnEndEntryId: string
        title: string
        environmentId: string
        cwd: string
      }
      key: string
    }) => kind === 'branch'
      ? request('POST /api/workspaces/{workspaceId}/sessions/{id}/branches', { path, body }, { idempotencyKey: key })
      : forkBody ? request('POST /api/chat-spaces/{spaceId}/forks', {
        path: { spaceId }, body: forkBody,
      }, { idempotencyKey: key }) : Promise.reject(new Error('Fork placement is required')),
    retry: false,
    onSuccess: () => { void cache.invalidateQueries({ queryKey: workspaceKeys.tree(spaceId) }) },
  })
  const nameConflict = isConflictReason(create.error, 'THREAD_NAME_EXISTS')
  const validationRejected = create.error instanceof ApiError && create.error.status === 400
    && create.error.code === 'validation' && Boolean(create.error.reason?.trim() || create.error.detail?.trim())
  const rejected = nameConflict || validationRejected || isConflictReason(create.error, 'IDEMPOTENCY_KEY_REUSED')
  const frozen = create.isError && !rejected ? create.variables : undefined
  const error = frozen ? t('workspace.createOutcomeUnknown')
    : nameConflict ? t('ai.chat.branch.nameConflict')
    : create.error ? apiErrorDetail(create.error) ?? create.error.message : null
  return <Dialog className="turn-cut-dialog" ariaLabelledBy={`${inputId}-title`}
    onClose={onClose} pending={create.isPending} initialFocusSelector="input">
    <form className="turn-cut-form" onSubmit={(event) => {
      event.preventDefault()
      if (create.isPending) return
      const attempt = frozen ?? (canCreate && title ? {
        kind, path: { workspaceId: spaceId, id: sessionId },
        body: { title, sourceThreadId, turnEndEntryId },
        forkBody: placement ? {
          sourceSessionId: sessionId, sourceThreadId, turnEndEntryId, title,
          environmentId: placement.environmentId, cwd: placement.cwd,
        } : undefined,
        key: createUuid(),
      } : undefined)
      if (attempt) create.mutate(attempt, { onSuccess: ({ threadId }) => onCreated(threadId) })
    }}>
      <h2 id={`${inputId}-title`}>{t(kind === 'branch' ? 'ai.chat.branch.fromHere' : 'ai.chat.branch.forkSession')}</h2>
      <div className="turn-cut-field">
        <FieldLabel htmlFor={inputId}>{t(kind === 'branch' ? 'ai.runtime.branch.branchName' : 'ai.runtime.branch.sessionName')}</FieldLabel>
        <TextInput ref={inputRef} id={inputId} value={name} required disabled={create.isPending || frozen != null}
          aria-invalid={error != null} aria-describedby={error ? `${inputId}-error` : undefined}
          onChange={(event) => {
            setName(event.target.value)
            if (create.isError) create.reset()
          }} />
        {error && <FieldError id={`${inputId}-error`} role="alert">{error}</FieldError>}
      </div>
      {hasUnsent && <Checkbox checked={continueWithoutDraft} onChange={setContinueWithoutDraft}
        disabled={create.isPending || frozen != null} label={t('ai.runtime.branch.continueWithoutDraft')} />}
      <div className="turn-cut-actions">
        <Button type="button" variant="secondary" onClick={onClose} disabled={create.isPending}>{t('shared.cancel')}</Button>
        <Button type="submit" disabled={!frozen && !canCreate} loading={create.isPending}>
          {t(frozen ? 'workspace.retryCreation' : 'ai.runtime.branch.create')}
        </Button>
      </div>
    </form>
  </Dialog>
}
