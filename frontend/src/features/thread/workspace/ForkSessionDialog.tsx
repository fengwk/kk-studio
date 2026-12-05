import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useEffect, useId, useRef, useState, type FormEvent } from 'react'
import { normalizeThreadName } from '@/features/thread/thread-name'
import { workspaceKeys } from '@/features/workspace/queries'
import { apiErrorDetail, request } from '@/shared/api/client'
import type { ChatSpaceForksRequest } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Dialog } from '@/shared/ui/overlays/Dialog'

export function ForkSessionDialog({ spaceId, sourceSessionId, sourceThreadId, turnEndEntryId, title, placement,
  hasUnsent, onCreated, onClose }: {
  spaceId: string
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
  const [continueWithoutDraft, setContinueWithoutDraft] = useState(false)
  const [frozen, setFrozen] = useState<{ body: ChatSpaceForksRequest; key: string }>()
  const normalizedTitle = normalizeThreadName(name)
  const mutation = useMutation({
    mutationFn: ({ body, key }: { body: ChatSpaceForksRequest; key: string }) => request(
      'POST /api/chat-spaces/{spaceId}/forks', { path: { spaceId }, body }, { idempotencyKey: key },
    ),
    retry: false,
    onSuccess: () => { void cache.invalidateQueries({ queryKey: workspaceKeys.tree(spaceId) }) },
  })
  useEffect(() => { inputRef.current?.select() }, [])

  const error = frozen ? t('workspace.createOutcomeUnknown')
    : mutation.error ? apiErrorDetail(mutation.error) ?? mutation.error.message : null
  const canCreate = normalizedTitle != null && (!hasUnsent || continueWithoutDraft)

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (mutation.isPending) return
    const attempt = frozen ?? (canCreate && normalizedTitle ? {
      body: {
        sourceSessionId, sourceThreadId, turnEndEntryId, title: normalizedTitle,
        environmentId: placement.environmentId, cwd: placement.cwd,
      },
      key: createUuid(),
    } : undefined)
    if (!attempt) return
    setFrozen(attempt)
    mutation.mutate(attempt, { onSuccess: ({ threadId }) => onCreated(threadId) })
  }

  return <Dialog className="turn-cut-dialog" ariaLabelledBy={`${inputId}-title`}
    onClose={onClose} pending={mutation.isPending} initialFocusSelector="input">
    <form className="turn-cut-form" onSubmit={submit}>
      <h2 id={`${inputId}-title`}>{t('ai.chat.branch.forkSession')}</h2>
      <div className="turn-cut-field">
        <FieldLabel htmlFor={inputId}>{t('ai.runtime.branch.sessionName')}</FieldLabel>
        <TextInput ref={inputRef} id={inputId} value={name} required disabled={mutation.isPending || frozen != null}
          aria-invalid={error != null} aria-describedby={error ? `${inputId}-error` : undefined}
          onChange={event => setName(event.target.value)} />
        {error && <FieldError id={`${inputId}-error`} role="alert">{error}</FieldError>}
      </div>
      {hasUnsent && <Checkbox checked={continueWithoutDraft} onChange={setContinueWithoutDraft}
        disabled={mutation.isPending || frozen != null} label={t('ai.runtime.branch.continueWithoutDraft')} />}
      <div className="turn-cut-actions">
        <Button type="button" variant="secondary" onClick={onClose} disabled={mutation.isPending}>{t('shared.cancel')}</Button>
        <Button type="submit" disabled={!frozen && !canCreate} loading={mutation.isPending}>
          {t(frozen ? 'workspace.retryCreation' : 'ai.runtime.branch.create')}
        </Button>
      </div>
    </form>
  </Dialog>
}
