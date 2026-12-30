import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Folder } from 'lucide-react'
import { useRef, useState } from 'react'
import { IdeOpenButton } from '@/features/environment/ide/IdeOpenButton'
import type { PaneRendererProps, PaneTarget } from '@/features/chat-space/pane-target'
import { chatSpaceKeys, threadWorkspaceQuery } from '@/features/chat-space/queries'
import { apiErrorDetail, request } from '@/shared/api/client'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import './workspace-panel.css'

/** Branch workspace entry: actual cwd, mode, file-version availability, and explicit managed baseline rebuild. */
export function WorkspacePanel({ spaceId, threadId, fallbackCwd, canRebuild, ide }: {
  spaceId: string
  threadId: string
  fallbackCwd?: string
  canRebuild: boolean
  ide?: { environmentId: string } & Pick<PaneRendererProps<PaneTarget>, 'open' | 'openBeside'>
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  const [confirmSnapshot, setConfirmSnapshot] = useState<{ spaceId: string; threadId: string; cwd: string }>()
  const submitLock = useRef(false)
  const workspace = useQuery(threadWorkspaceQuery(spaceId, threadId))
  const rebuild = useMutation({
    mutationFn: (target: { spaceId: string; threadId: string }) => request('POST /api/chat-spaces/{spaceId}/threads/{threadId}/workspace/rebuild', {
      path: target, body: { confirm: true },
    }),
    onSuccess: (next, target) => {
      const key = chatSpaceKeys.threadWorkspace(target.spaceId, target.threadId)
      client.setQueryData(key, next)
      void client.invalidateQueries({ queryKey: key, exact: true })
      setConfirmSnapshot(undefined)
    },
    onSettled: () => { submitLock.current = false },
  })
  const status = workspace.data && typeof workspace.data.cwd === 'string'
    && (workspace.data.mode === 'MANAGED' || workspace.data.mode === 'EXISTING') ? workspace.data : undefined
  const cwd = status?.cwd || fallbackCwd || ''
  const statusFresh = workspace.isSuccess && !workspace.isRefetchError && workspace.dataUpdatedAt >= workspace.errorUpdatedAt
  const canShowRebuild = Boolean(status && statusFresh && status.rebuildable === true && canRebuild)
  const snapshot = confirmSnapshot
  const snapshotMatches = Boolean(snapshot && snapshot.spaceId === spaceId && snapshot.threadId === threadId && snapshot.cwd === cwd)
  const canSubmitRebuild = Boolean(canShowRebuild && snapshotMatches && !rebuild.isPending)
  const contextKey = JSON.stringify([spaceId, threadId, cwd, canShowRebuild])
  const [previousContextKey, setPreviousContextKey] = useState(contextKey)
  if (previousContextKey !== contextKey) {
    // Synchronous render-time reset: branch/cwd switches or eligibility loss cancel before commit.
    setPreviousContextKey(contextKey)
    setConfirmSnapshot(undefined)
  }

  const versionText = !status
    ? ''
    : status.mode === 'EXISTING'
      ? t('chatSpace.workspaceExistingUnmanaged')
      : status.commit
        ? t('chatSpace.workspaceVersionReady')
        : status.unavailableReason || t('chatSpace.workspaceVersionMissing')

  function requestRebuildConfirm() {
    if (!canShowRebuild || submitLock.current || rebuild.isPending) return
    rebuild.reset()
    setConfirmSnapshot({ spaceId, threadId, cwd })
  }

  function confirmRebuild() {
    if (!snapshot || !canSubmitRebuild || submitLock.current) return
    submitLock.current = true
    rebuild.mutate({ spaceId: snapshot.spaceId, threadId: snapshot.threadId })
  }

  return <section className="thread-workspace" aria-label={t('chatSpace.workspaceStatusLabel')}>
    {workspace.isPending && <LoadingIndicator size="sm" label={t('chatSpace.loading')} />}
    {(workspace.isError || (status && !statusFresh)) && <div className="thread-workspace-bar" role="status">
      <span>{t('chatSpace.workspaceStatusUnavailable')}</span>
      <Button size="compact" variant="secondary" aria-label={t('chatSpace.workspaceRetry')} disabled={workspace.isFetching}
        onClick={() => void workspace.refetch()}>{t('shared.retry')}</Button>
    </div>}
    {status && <div className="thread-workspace-bar">
      <Folder aria-hidden="true" />
      <span className="thread-workspace-cwd" title={cwd}>{cwd}</span>
      <span>{t(status.mode === 'MANAGED' ? 'chatSpace.workspaceManagedShort' : 'chatSpace.workspaceExistingShort')}</span>
      <span>{versionText}</span>
      {ide && statusFresh && status.cwd && <IdeOpenButton spaceId={spaceId} directory={status.cwd} {...ide} />}
      {canShowRebuild && <Button size="compact" variant="secondary" disabled={rebuild.isPending}
        onClick={requestRebuildConfirm}>{t('chatSpace.workspaceRebuild')}</Button>}
    </div>}
    {snapshot && snapshotMatches && canShowRebuild && <Dialog title={t('chatSpace.workspaceRebuildTitle')}
      onClose={() => { if (!rebuild.isPending) { setConfirmSnapshot(undefined); rebuild.reset() } }}
      pending={rebuild.isPending}>
      <div className="modal-body turn-cut-form">
        <p>{t('chatSpace.workspaceRebuildPrompt', { cwd: snapshot.cwd })}</p>
        {rebuild.isError && <FieldError role="alert">{apiErrorDetail(rebuild.error) ?? rebuild.error.message}</FieldError>}
      </div>
      <div className="modal-footer">
        <Button type="button" variant="secondary" disabled={rebuild.isPending}
          onClick={() => { setConfirmSnapshot(undefined); rebuild.reset() }}>{t('shared.cancel')}</Button>
        <Button type="button" loading={rebuild.isPending} disabled={!canSubmitRebuild} onClick={confirmRebuild}>
          {t('chatSpace.workspaceRebuild')}
        </Button>
      </div>
    </Dialog>}
  </section>
}
