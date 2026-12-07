import { useQuery } from '@tanstack/react-query'
import { RefreshCw } from 'lucide-react'
import { request } from '@/shared/api/client'
import type { ChatSpaceDTO, HarnessActorThreadDTO, InteractionDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { formatBackendDate } from '@/shared/lib/date-format'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Button } from '@/shared/ui/controls/Button'
import { InteractionCardBody } from '@/features/thread/runtime/interactions/InteractionCardBody'
import { useInteractionsController } from '@/features/thread/runtime/interactions/useInteractionsController'
import { interactionActionId, interactionIdentity } from '@/shared/lib/interactions'
import './status-panel.css'

type OpenThread = (spaceId: string, threadId: string) => void

/** Status is a cross-space HTTP read model; only the destination workspace opens its pane. */
export function StatusPanel({ spaces, onOpenThread }: { spaces: ChatSpaceDTO[]; onOpenThread: OpenThread }) {
  const { t } = useI18n()
  const threads = useQuery({
    queryKey: ['chatSpace', 'actor-threads'],
    queryFn: () => request('GET /api/harness/actor-threads', {}),
    staleTime: 0,
    refetchOnMount: true,
    refetchOnWindowFocus: true,
  })
  const interactions = useInteractionsController(null, 100)
  const actionable = interactions.items.filter(item => item.type !== 'ENVIRONMENT_WAIT')
  const waitingRoots = new Set(actionable.map(item => item.rootThreadId))
  const waiting = (threads.data ?? []).filter(thread => waitingRoots.has(thread.threadId))
  const running = (threads.data ?? []).filter(thread => thread.status === 'RUNNING' && !waitingRoots.has(thread.threadId))
  const failed = (threads.data ?? []).filter(thread => thread.status === 'FAILED' && !waitingRoots.has(thread.threadId))
  const completed = (threads.data ?? []).filter(thread => thread.status === 'COMPLETED' && !waitingRoots.has(thread.threadId))

  return <section className="chat-space-status" aria-label={t('chatSpace.status')}>
    <header className="chat-space-status-header">
      <h2>{t('chatSpace.status')}</h2>
      <IconButton label={t('chatSpace.refreshStatus')} disabled={threads.isFetching} onClick={() => void threads.refetch()}>
        <RefreshCw aria-hidden="true" />
      </IconButton>
    </header>
    {threads.isLoading && <StateBlock title={t('chatSpace.statusLoading')} />}
    {threads.isError && <StateBlock title={t('chatSpace.statusUnavailable')} tone="danger"
      action={<Button variant="secondary" size="compact" disabled={threads.isFetching} onClick={() => void threads.refetch()}>{t('shared.retry')}</Button>} />}
    {!threads.isLoading && !threads.isError && <>
      <section className="chat-space-status-section">
        <h2>{t('chatSpace.waitingForMe')}</h2>
        {waiting.length === 0 && actionable.length === 0
          ? <p className="chat-space-status-empty">{t('chatSpace.statusEmpty')}</p>
          : <>
            {waiting.map(thread => <ThreadRow key={thread.threadId} thread={thread} onOpen={onOpenThread} />)}
            {actionable.map(item => <InteractionRow key={interactionIdentity(item)} item={item} spaces={spaces}
              onOpen={onOpenThread} onSuccess={() => interactions.removeItem(interactionActionId(item))} />)}
            {interactions.hasMore && <button type="button" className="chat-space-status-more" disabled={interactions.isFetchingMore} onClick={() => void interactions.loadMore()}>{t('chatSpace.loadMoreWaiting')}</button>}
          </>}
      </section>
      <StatusGroup title={t('chatSpace.running')} rows={running} onOpen={onOpenThread} />
      <StatusGroup title={t('chatSpace.failed')} rows={failed} onOpen={onOpenThread} />
      <StatusGroup title={t('chatSpace.completed')} rows={completed} onOpen={onOpenThread} />
    </>}
  </section>
}

function StatusGroup({ title, rows, onOpen }: {
  title: string
  rows: HarnessActorThreadDTO[]
  onOpen: OpenThread
}) {
  return <section className="chat-space-status-section"><h2>{title}</h2>
    {rows.map(thread => <ThreadRow key={thread.threadId} thread={thread} onOpen={onOpen} />)}
  </section>
}

function ThreadRow({ thread, onOpen }: {
  thread: HarnessActorThreadDTO
  onOpen: OpenThread
}) {
  return <button className="chat-space-status-thread" type="button" onClick={() => onOpen(thread.chatSpaceId, thread.threadId)}>
    <span title={thread.name}>{thread.name}</span>
    <span title={thread.chatSpaceName} className="chat-space-status-thread-space">{thread.chatSpaceName}</span>
    <time dateTime={new Date(thread.updatedAt).toISOString()}>{formatBackendDate(thread.updatedAt)}</time>
  </button>
}

function InteractionRow({ item, spaces, onOpen, onSuccess }: {
  item: InteractionDTO; spaces: ChatSpaceDTO[]; onOpen: OpenThread; onSuccess: () => void
}) {
  const { source, rootThreadId } = item
  return <article className="chat-space-status-interaction">
    {source.kind === 'CHAT_SPACE' && <Button variant="secondary" size="compact" className="chat-space-status-source"
      onClick={() => onOpen(source.id, rootThreadId)}><span>{spaces.find(space => space.id === source.id)?.title ?? source.title}</span></Button>}
    <InteractionCardBody item={item} onSuccess={onSuccess} />
  </article>
}
