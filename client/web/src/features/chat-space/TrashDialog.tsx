import { useCallback, useEffect, useRef, useState } from 'react'
import { useInfiniteQuery, useQueryClient } from '@tanstack/react-query'
import { RotateCcw, Trash2 } from 'lucide-react'
import { ApiError } from '@/shared/api/client'
import type { ChatSpaceDTO, ChatSpaceTreeDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Select } from '@/shared/ui/controls/Select'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { listTrash, previewDeletion, purgeSession, restoreSession } from './chat-space-api'
import { chatSpaceKeys } from './queries'
import { useChatSpaceTrashRealtime } from './useChatSpaceRealtime'

function lostAccess(error: unknown) {
  return error instanceof ApiError && (error.status === 403 || error.status === 404)
}

export function TrashDialog({ space, groups, close }: {
  space: ChatSpaceDTO
  groups: ChatSpaceTreeDTO['groups']
  close: () => void
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  const [target, setTarget] = useState('root')
  const [pending, setPending] = useState(false)
  const [failed, setFailed] = useState(false)
  const [preview, setPreview] = useState<{ id: string; scope: Awaited<ReturnType<typeof previewDeletion>> }>()
  const queryKey = [...chatSpaceKeys.space(space.id), 'trash']
  const revoke = useCallback(() => {
    close()
    void client.invalidateQueries({ queryKey: chatSpaceKeys.members(space.id) })
  }, [client, close, space.id])
  useChatSpaceTrashRealtime(space.id, true, revoke)
  const trash = useInfiniteQuery({
    queryKey, retry: false,
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam, signal }) => listTrash(space.id, pageParam, signal),
    getNextPageParam: page => page.length > 20 ? page[19]!.sessionId : undefined,
  })
  const denied = lostAccess(trash.error)
  useEffect(() => { if (denied) revoke() }, [denied, revoke])
  const writable = space.archivedAt == null
  const previewEpoch = useRef(0)
  useEffect(() => {
    if (!writable) {
      previewEpoch.current++
      setPreview(undefined)
    }
  }, [writable])
  if (denied) return null
  const items = trash.isSuccess ? trash.data.pages.flatMap(page => page.slice(0, 20)) : []
  const byId = new Map(groups.map(group => [group.id, group]))
  const destinations = groups.map(group => {
    let label = group.name
    for (let parent = group.parentId; parent; parent = byId.get(parent)?.parentId) {
      label = `${byId.get(parent)!.name} / ${label}`
    }
    return { value: group.id, label }
  })
  async function run(action: () => Promise<void>) {
    setPending(true)
    setFailed(false)
    setPreview(undefined)
    try {
      await action()
    } catch (error) {
      if (lostAccess(error)) revoke()
      else setFailed(true)
    } finally {
      setPending(false)
    }
  }
  const refresh = () => client.resetQueries({ queryKey, exact: true })
  return <>
    <Dialog title={t('chatSpace.trash')} onClose={close} pending={pending} className="modal-touch-target">
      <div className="modal-body chat-space-space-fields">
        {trash.isPending && <span>{t('chatSpace.loading')}</span>}
        {(failed || trash.isError) && <span role="alert">{t('shared.requestFailed')}</span>}
        {trash.isError && <Button onClick={() => void refresh()}>{t('shared.retry')}</Button>}
        {trash.isSuccess && !items.length && <span>{t('chatSpace.emptyTrash')}</span>}
        {writable && items.length > 0 && <div className="chat-space-space-actions">
          <span>{t('chatSpace.restoreTo')}</span>
          <Select touch aria-label={t('chatSpace.restoreTo')} value={target} disabled={pending} onChange={setTarget}
            options={[{ value: 'root', label: t('chatSpace.rootFolder') }, ...destinations]} />
        </div>}
        <ul className="chat-space-space-list">
          {items.map(({ sessionId, title }) => <li className="chat-space-space-row" key={sessionId}>
            <span className="chat-space-space-name">{title || sessionId}</span>
            {writable && <>
              <IconButton label={t('chatSpace.restoreSession')} disabled={pending || (target !== 'root' && !byId.has(target))}
                onClick={() => void run(async () => {
                  await restoreSession(space.id, sessionId, target === 'root' ? null : target)
                  await refresh()
                })}><RotateCcw /></IconButton>
              <IconButton label={t('chatSpace.permanentDelete')} disabled={pending}
                onClick={() => void run(async () => {
                  const epoch = previewEpoch.current
                  const scope = await previewDeletion(space.id, sessionId)
                  if (epoch === previewEpoch.current) setPreview({ id: sessionId, scope })
                })}><Trash2 /></IconButton>
            </>}
          </li>)}
        </ul>
        {trash.hasNextPage && <Button loading={trash.isFetchingNextPage} onClick={() => void trash.fetchNextPage()}>{t('chatSpace.moreTrash')}</Button>}
      </div>
    </Dialog>
    <ConfirmActionModal pending={pending} onClose={() => setPreview(undefined)} modal={preview && writable && trash.isSuccess ? {
      title: t('chatSpace.deleteScope', { sessions: preview.scope.sessions.length, threads: preview.scope.threads.length }),
      description: [
        preview.scope.sessions.map(item => `${item.title} (#${item.id})`).join(', '),
        preview.scope.threads.map(thread => `#${thread.id}`).join(', '),
      ].filter(Boolean).join(' · '),
      tone: 'danger', confirmLabel: t('chatSpace.permanentDelete'),
      onConfirm: () => void run(async () => {
        await purgeSession(space.id, preview.id, preview.scope.confirmation)
        await refresh()
      }),
    } : null} />
  </>
}
