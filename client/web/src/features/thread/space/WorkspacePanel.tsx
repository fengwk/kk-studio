import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Folder } from 'lucide-react'
import { useEffect, useRef, useState } from 'react'
import { IdeOpenButton } from '@/features/environment/ide/IdeOpenButton'
import type { PaneRendererProps, PaneTarget } from '@/features/space/pane-target'
import { spaceKeys, threadWorkspaceQuery } from '@/features/space/queries'
import { ApiError, PageAccountAbortError, apiErrorDetail, isConflictReason, isDefiniteWriteFailure, request } from '@/shared/api/client'
import type { SpaceTreeSession, SpaceWorkspaceRebuildPreviewDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import './workspace-panel.css'

const CONFIRMATION_MINUTES = 5
const REBUILD_REASONS = {
  REPOSITORY_CORRUPT: 'space.workspaceRepositoryCorrupt',
  UNSAFE_GIT_CONFIG: 'space.workspaceUnsafeGitConfig',
  WORKTREE_GIT_FILE_MISSING: 'space.workspaceGitFileMissing',
  THREAD_BRANCH_MISSING: 'space.workspaceBranchMissing',
} as const

type Review = { phase: 'loading' | 'stale' } | {
  phase: 'ready'
  scope: SpaceWorkspaceRebuildPreviewDTO
  deadline: number
}

type Notice = { target: string; message: string; check?: 'access' | 'unknown' }

/** Branch workspace status and explicit, server-scoped managed baseline rebuild. */
export function WorkspacePanel({ spaceId, threadId, placement, fallbackCwd, canRebuild, ide }: {
  spaceId: string
  threadId: string
  placement?: Pick<SpaceTreeSession, 'id' | 'title' | 'environmentId' | 'threads'> | null
  fallbackCwd?: string
  canRebuild: boolean
  ide?: { environmentId: string; environmentName?: string | null } & Pick<PaneRendererProps<PaneTarget>, 'open' | 'openBeside'>
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  const workspace = useQuery(threadWorkspaceQuery(spaceId, threadId))
  const [review, setReview] = useState<Review>()
  const [notice, setNotice] = useState<Notice>()
  const [pending, setPending] = useState<'preview' | 'rebuild'>()
  const requestLock = useRef(false)
  const status = workspace.data && typeof workspace.data.cwd === 'string'
    && (workspace.data.mode === 'MANAGED' || workspace.data.mode === 'EXISTING') ? workspace.data : undefined
  const cwd = status?.cwd || fallbackCwd || ''
  const statusFresh = workspace.isSuccess && !workspace.isRefetchError && workspace.dataUpdatedAt >= workspace.errorUpdatedAt
  const target = JSON.stringify([spaceId, threadId])
  const failure = notice?.target === target ? notice : undefined
  const canShowRebuild = status?.mode === 'MANAGED' && statusFresh && status.rebuildable === true && canRebuild
  const canPreview = canShowRebuild && !workspace.isFetching && !failure?.check
  const sessionId = placement?.id
  const environmentId = placement?.environmentId ?? ide?.environmentId
  const contextKey = JSON.stringify([target, sessionId, environmentId, cwd, status?.unavailableReason, canShowRebuild])
  const [previousContextKey, setPreviousContextKey] = useState(contextKey)
  if (previousContextKey !== contextKey) {
    // Leaving the scope or losing eligibility destroys the review, even on A → B → A.
    setPreviousContextKey(contextKey)
    setReview(undefined)
  }
  const ready = review?.phase === 'ready' ? review : undefined
  useEffect(() => {
    if (!ready || pending === 'rebuild') return
    const timer = setTimeout(() => {
      setReview(current => current === ready ? { phase: 'stale' } : current)
    }, ready.deadline - Date.now())
    return () => clearTimeout(timer)
  }, [pending, ready])

  function reasonText(reason: string) {
    return Object.hasOwn(REBUILD_REASONS, reason) ? t(REBUILD_REASONS[reason as keyof typeof REBUILD_REASONS]) : reason
  }

  function branchTitle(id: string) {
    return placement?.threads.find(thread => thread.id === id)?.title || id
  }

  const versionText = !status
    ? ''
    : status.mode === 'EXISTING'
      ? t('space.workspaceExistingUnmanaged')
      : status.commit
        ? t('space.workspaceVersionReady')
        : status.unavailableReason ? reasonText(status.unavailableReason) : t('space.workspaceVersionMissing')

  function refreshAffected(threads: readonly string[]) {
    for (const id of threads) {
      void client.invalidateQueries({ queryKey: spaceKeys.threadWorkspace(spaceId, id), exact: true })
    }
  }

  function reportFailure(error: unknown, submitted: boolean) {
    const httpStatus = error instanceof ApiError ? error.status : undefined
    const denied = error instanceof PageAccountAbortError || httpStatus === 401 || httpStatus === 403 || httpStatus === 404
    // The server can lose visibility or its host stamp even after the host has rebuilt.
    const unknown = submitted && (httpStatus === 404 || isConflictReason(error, 'HOST_PREPARATION_STALE')
      || !isDefiniteWriteFailure(error, false))
    const stale = isConflictReason(error, 'WORKSPACE_CONFIRMATION_REQUIRED') || isConflictReason(error, 'WORKSPACE_PLACEMENT_CHANGED')
    const key = denied ? (unknown ? 'space.workspaceRebuildAccessUnknown' : 'space.workspaceRebuildAccessLost')
      : unknown ? 'space.workspaceRebuildUnknown'
        : stale ? 'space.workspaceRebuildStale' : undefined
    setNotice({
      target,
      message: key ? t(key) : apiErrorDetail(error) ?? t(submitted ? 'space.workspaceRebuildFailed' : 'space.workspacePreviewFailed'),
      check: unknown ? 'unknown' : denied ? 'access' : undefined,
    })
  }

  async function previewRebuild() {
    if (!canPreview || requestLock.current) return
    const opening: Review = { phase: 'loading' }
    // The API does not expose expiresAt. This local bound starts before issuance; the server decides validity.
    const deadline = Date.now() + CONFIRMATION_MINUTES * 60_000
    requestLock.current = true
    setPending('preview')
    setNotice(undefined)
    setReview(opening)
    try {
      const scope = await request('POST /api/spaces/{spaceId}/threads/{threadId}/workspace/rebuild-confirmation', {
        path: { spaceId, threadId },
      })
      const matches = scope && isCanonicalUuid(scope.confirmation) && scope.threadId === threadId && scope.cwd === cwd
        && isCanonicalPositiveSigned64(scope.sessionId) && (sessionId == null || scope.sessionId === sessionId)
        && isCanonicalPositiveSigned64(scope.environmentId) && (environmentId == null || scope.environmentId === environmentId)
        && typeof scope.reason === 'string' && Array.isArray(scope.threads)
        && scope.threads.includes(threadId) && scope.threads.every(isCanonicalPositiveSigned64)
      setReview(current => current !== opening ? current : matches ? { phase: 'ready', scope, deadline } : { phase: 'stale' })
      if (!matches) refreshAffected([threadId])
    } catch (error) {
      setReview(current => current === opening ? undefined : current)
      reportFailure(error, false)
      if (!(error instanceof PageAccountAbortError)) refreshAffected([threadId])
    } finally {
      setPending(undefined)
      requestLock.current = false
    }
  }

  async function confirmRebuild() {
    if (!ready || !canPreview || requestLock.current) return
    if (Date.now() >= ready.deadline) {
      setReview({ phase: 'stale' })
      return
    }
    requestLock.current = true
    setPending('rebuild')
    const { scope } = ready
    try {
      // This POST is not replayable. Neither transport failures nor reconnects can resend it.
      const next = await request('POST /api/spaces/{spaceId}/threads/{threadId}/workspace/rebuild', {
        path: { spaceId, threadId: scope.threadId }, body: { confirmation: scope.confirmation },
      })
      if (next?.mode !== 'MANAGED' || next.cwd !== scope.cwd || !next.commit?.trim() || next.rebuildable !== false) {
        throw new Error('Missing rebuild receipt')
      }
      client.setQueryData(spaceKeys.threadWorkspace(spaceId, scope.threadId), next)
      refreshAffected(scope.threads)
    } catch (error) {
      reportFailure(error, true)
      if (!(error instanceof PageAccountAbortError)) refreshAffected(scope.threads)
    } finally {
      setReview(undefined)
      setPending(undefined)
      requestLock.current = false
    }
  }

  async function checkStatus() {
    const checked = await workspace.refetch()
    if (failure?.check === 'access' && checked.isSuccess && checked.data.rebuildable === true) {
      setNotice(current => current === failure ? undefined : current)
    }
    // GET shows current state, not a receipt for an unconfirmed rebuild.
  }

  function closeReview() {
    if (pending !== 'rebuild') setReview(undefined)
  }

  return <section className="thread-workspace" aria-label={t('space.workspaceStatusLabel')}>
    {workspace.isPending && <LoadingIndicator size="sm" label={t('space.loading')} />}
    {(workspace.isError || (status && !statusFresh)) && <div className="thread-workspace-bar" role="status">
      <span>{t('space.workspaceStatusUnavailable')}</span>
      {!failure?.check && <Button size="compact" variant="secondary" aria-label={t('space.workspaceRetry')} disabled={workspace.isFetching}
        onClick={() => void workspace.refetch()}>{t('shared.retry')}</Button>}
    </div>}
    {status && <div className="thread-workspace-bar">
      <Folder aria-hidden="true" />
      <span className="thread-workspace-cwd" title={cwd}>{cwd}</span>
      <span>{t(status.mode === 'MANAGED' ? 'space.workspaceManagedShort' : 'space.workspaceExistingShort')}</span>
      <span>{versionText}</span>
      {ide && statusFresh && status.cwd && <IdeOpenButton directory={status.cwd} {...ide} />}
      {canShowRebuild && !failure?.check && <Button size="compact" variant="secondary" disabled={pending != null || !!review || !canPreview}
        onClick={previewRebuild}>{t('space.workspacePreviewRebuild')}</Button>}
    </div>}
    {failure && <div className="thread-workspace-bar">
      <FieldError role="alert">{failure.message}</FieldError>
      {failure.check && <Button size="compact" variant="secondary" disabled={workspace.isFetching}
        onClick={checkStatus}>{t('space.workspaceCheckStatus')}</Button>}
    </div>}
    {review && canShowRebuild && <Dialog title={t('space.workspaceRebuildTitle')}
      onClose={closeReview} pending={pending === 'rebuild'}>
      <div className="modal-body turn-cut-form">
        {review.phase === 'loading' && <LoadingIndicator size="sm" label={t('space.workspacePreviewLoading')} />}
        {review.phase === 'stale' && <FieldError role="alert">{t('space.workspaceRebuildStale')}</FieldError>}
        {ready && <>
          <p>{t('space.workspaceRebuildPrompt')}</p>
          <dl className="thread-workspace-scope">
            <dt>{t('space.scheduleCwd')}</dt><dd>{ready.scope.cwd}</dd>
            <dt>{t('space.scheduleEnvironment')}</dt>
            <dd title={ready.scope.environmentId}>
              {(ide?.environmentId === ready.scope.environmentId && ide.environmentName) || ready.scope.environmentId}
            </dd>
            <dt>{t('space.workspaceRebuildSession')}</dt>
            <dd title={ready.scope.sessionId}>{placement?.title || ready.scope.sessionId}</dd>
            <dt>{t('space.workspaceRebuildTarget')}</dt>
            <dd title={ready.scope.threadId}>{branchTitle(ready.scope.threadId)}</dd>
            <dt>{t('space.workspaceRebuildThreads')}</dt>
            <dd><ul>{ready.scope.threads.map(id => <li key={id} title={id}>{branchTitle(id)}</li>)}</ul></dd>
            <dt>{t('space.workspaceRebuildReason')}</dt><dd>{reasonText(ready.scope.reason)}</dd>
          </dl>
          <p className="space-space-hint">{t('space.workspaceRebuildExpiry', { minutes: CONFIRMATION_MINUTES })}</p>
        </>}
      </div>
      <div className="modal-footer">
        <Button type="button" variant="secondary" data-autofocus disabled={pending === 'rebuild'}
          onClick={closeReview}>{t('shared.cancel')}</Button>
        <Button type="button" loading={pending === 'rebuild'} disabled={!ready || !canPreview || pending != null} onClick={confirmRebuild}>
          {t('space.workspaceRebuild')}
        </Button>
      </div>
    </Dialog>}
  </section>
}
