import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Folder } from 'lucide-react'
import { useState } from 'react'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { apiErrorDetail, request } from '@/shared/api/client'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import './workspace-panel.css'

/** Branch workspace entry: actual cwd, mode, file-version availability, and explicit managed baseline rebuild. */
export function WorkspacePanel({ spaceId, threadId, fallbackCwd, canRebuild }: {
  spaceId: string
  threadId: string
  fallbackCwd?: string
  canRebuild: boolean
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  const [confirming, setConfirming] = useState(false)
  const key = chatSpaceKeys.threadWorkspace(spaceId, threadId)
  const workspace = useQuery({
    queryKey: key,
    queryFn: ({ signal }) => request('GET /api/chat-spaces/{spaceId}/threads/{threadId}/workspace', {
      path: { spaceId, threadId },
    }, { signal }),
    retry: false,
  })
  const rebuild = useMutation({
    mutationFn: () => request('POST /api/chat-spaces/{spaceId}/threads/{threadId}/workspace/rebuild', {
      path: { spaceId, threadId },
    }),
    onSuccess: next => {
      client.setQueryData(key, next)
      setConfirming(false)
    },
  })
  const status = workspace.data && typeof workspace.data.cwd === 'string'
    && (workspace.data.mode === 'MANAGED' || workspace.data.mode === 'EXISTING') ? workspace.data : undefined
  const cwd = status?.cwd || fallbackCwd || ''
  const versionText = !status
    ? ''
    : status.mode === 'EXISTING'
      ? t('chatSpace.workspaceExistingUnmanaged')
      : status.commit
        ? t('chatSpace.workspaceVersionReady')
        : status.unavailableReason || t('chatSpace.workspaceVersionMissing')

  return <section className="thread-workspace" aria-label={t('chatSpace.workspaceStatusLabel')}>
    {workspace.isPending && <LoadingIndicator size="sm" label={t('chatSpace.loading')} />}
    {workspace.isError && <div className="thread-workspace-bar" role="status">
      <span>{t('chatSpace.workspaceStatusUnavailable')}</span>
      <Button size="compact" variant="secondary" aria-label={t('chatSpace.workspaceRetry')} disabled={workspace.isFetching}
        onClick={() => void workspace.refetch()}>{t('shared.retry')}</Button>
    </div>}
    {status && <div className="thread-workspace-bar">
      <Folder aria-hidden="true" />
      <span className="thread-workspace-cwd" title={cwd}>{cwd}</span>
      <span>{t(status.mode === 'MANAGED' ? 'chatSpace.workspaceManagedShort' : 'chatSpace.workspaceExistingShort')}</span>
      <span>{versionText}</span>
      {canRebuild && status.mode === 'MANAGED' && <Button size="compact" variant="secondary"
        onClick={() => setConfirming(true)}>
        {t('chatSpace.workspaceRebuild')}
      </Button>}
    </div>}
    {confirming && status && <Dialog title={t('chatSpace.workspaceRebuildTitle')}
      onClose={() => { if (!rebuild.isPending) { setConfirming(false); rebuild.reset() } }}
      pending={rebuild.isPending}>
      <div className="modal-body turn-cut-form">
        <p>{t('chatSpace.workspaceRebuildPrompt', { cwd })}</p>
        {rebuild.isError && <FieldError role="alert">{apiErrorDetail(rebuild.error) ?? rebuild.error.message}</FieldError>}
      </div>
      <div className="modal-footer">
        <Button type="button" variant="secondary" disabled={rebuild.isPending}
          onClick={() => { setConfirming(false); rebuild.reset() }}>{t('shared.cancel')}</Button>
        <Button type="button" loading={rebuild.isPending} disabled={rebuild.isPending}
          onClick={() => rebuild.mutate()}>{t('chatSpace.workspaceRebuild')}</Button>
      </div>
    </Dialog>}
  </section>
}
