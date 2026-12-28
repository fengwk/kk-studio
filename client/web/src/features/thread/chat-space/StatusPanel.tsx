import { useQuery, useQueryClient } from '@tanstack/react-query'
import { request } from '@/shared/api/client'
import type { ChatSpaceDTO, HarnessActorThreadDTO, InteractionDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { formatBackendDate } from '@/shared/lib/date-format'
import { isThreadActiveStatus } from '@/shared/lib/thread-execution-status'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { Button } from '@/shared/ui/controls/Button'
import { InteractionCardBody } from '../runtime/interactions/InteractionCardBody'
import { useInteractionsController } from '../runtime/interactions/useInteractionsController'
import { interactionActionId, interactionIdentity } from '@/shared/lib/interactions'
import { SidebarSection } from '@/features/chat-space/SidebarSection'
import './status-panel.css'

type OpenThread = (spaceId: string, threadId: string) => void

const actorThreadsKey = ['chatSpace', 'actor-threads'] as const

/** The workspace's account-scoped query client owns the snapshot; the shared socket invalidates it. */
export function StatusPanel({ spaces, onOpenThread }: { spaces: ChatSpaceDTO[]; onOpenThread: OpenThread }) {
  const { t } = useI18n()
  const client = useQueryClient()
  const threads = useQuery({
    queryKey: actorThreadsKey,
    queryFn: ({ signal }) => request('GET /api/harness/actor-threads', {}, { signal }),
  })
  const interactions = useInteractionsController(null, 100)
  async function syncThreads() {
    const active = { queryKey: actorThreadsKey, exact: true, type: 'active' } as const
    // A hint during a read may reflect a later commit. Share that read, then fetch its successor.
    const read = () => client.refetchQueries(active, { cancelRefetch: false })
    if (client.isFetching(active)) await read()
    await read()
  }
  useResourceSync({ kind: 'actor-threads' }, { sync: syncThreads, syncOn: name => name === 'changed' })
  useResourceSync({ kind: 'chat-spaces' }, {
    sync: () => Promise.all([syncThreads(), interactions.refresh()]),
    syncOnSubscribed: false, syncOn: name => name === 'changed',
  })
  const waitsLoaded = !interactions.isLoading && !interactions.isError
  const archivedSpaces = new Set(spaces.filter(space => space.archivedAt != null).map(space => space.id))
  const actionable = interactions.items.filter(item => item.type !== 'ENVIRONMENT_WAIT' && !archivedSpaces.has(item.spaceId))
  const waitingRoots = new Set(actionable.map(item => item.rootThreadId))
  const waiting = (threads.data ?? []).filter(thread => waitingRoots.has(thread.threadId))
  const running = (threads.data ?? []).filter(thread => isThreadActiveStatus(thread.status) && !waitingRoots.has(thread.threadId))
  const failed = (threads.data ?? []).filter(thread => thread.status === 'IDLE' && thread.lastExecution?.outcome === 'FAILED' && !waitingRoots.has(thread.threadId))
  const completed = (threads.data ?? []).filter(thread => thread.status === 'IDLE' && thread.lastExecution?.outcome === 'COMPLETED' && !waitingRoots.has(thread.threadId))
  const idle = (threads.data ?? []).filter(thread => thread.status === 'IDLE' && thread.lastExecution?.outcome !== 'COMPLETED' && thread.lastExecution?.outcome !== 'FAILED' && !waitingRoots.has(thread.threadId))

  return <section className="chat-space-sections" aria-label={t('chatSpace.status')}>
    {threads.isLoading && <LoadingIndicator label={t('chatSpace.statusLoading')} />}
    {threads.isError && <StateBlock title={t('chatSpace.statusUnavailable')} tone="danger"
      action={<Button variant="secondary" size="compact" disabled={threads.isFetching} onClick={() => void threads.refetch()}>{t('shared.retry')}</Button>} />}
    <SidebarSection title={t('chatSpace.waitingForMe')}
      count={threads.isSuccess && waitsLoaded && !interactions.hasMore ? actionable.length : undefined}>
      {threads.isSuccess && <>
        {interactions.isLoading && <LoadingIndicator label={t('chatSpace.statusLoading')} />}
        {interactions.isError && <p role="alert" className="chat-space-field-error">{t('shared.requestFailed')}</p>}
        {waitsLoaded && !interactions.hasMore && waiting.length === 0 && actionable.length === 0 && <p className="chat-space-section-note">{t('chatSpace.statusEmpty')}</p>}
        {waiting.map(thread => <ThreadRow key={thread.threadId} thread={thread} onOpen={onOpenThread} />)}
        {actionable.map(item => <InteractionRow key={interactionIdentity(item)} item={item} spaces={spaces}
          onOpen={onOpenThread} onSuccess={() => interactions.removeItem(interactionActionId(item))} />)}
        {interactions.hasMore && <button type="button" className="chat-space-status-more" disabled={interactions.isFetchingMore} onClick={() => void interactions.loadMore()}>{t('chatSpace.loadMoreWaiting')}</button>}
      </>}
    </SidebarSection>
    {threads.isSuccess && <>
      <StatusGroup title={t('chatSpace.running')} rows={running} onOpen={onOpenThread} />
      <StatusGroup title={t('chatSpace.completed')} rows={completed} onOpen={onOpenThread} />
      <StatusGroup title={t('chatSpace.failed')} rows={failed} onOpen={onOpenThread} />
      {idle.length > 0 && <StatusGroup title={t('chatSpace.idle')} rows={idle} onOpen={onOpenThread} />}
    </>}
  </section>
}

function StatusGroup({ title, rows, onOpen }: {
  title: string
  rows: HarnessActorThreadDTO[]
  onOpen: OpenThread
}) {
  const { t } = useI18n()
  return <SidebarSection title={title} count={rows.length}>
    {rows.length === 0 && <p className="chat-space-section-note">{t('chatSpace.none')}</p>}
    {rows.map(thread => <ThreadRow key={thread.threadId} thread={thread} onOpen={onOpen} />)}
  </SidebarSection>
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
  const { spaceId, rootThreadId } = item
  const { t } = useI18n()
  return <article className="chat-space-status-interaction">
    <Button variant="secondary" size="compact" className="chat-space-status-source"
      onClick={() => onOpen(spaceId, rootThreadId)}><span>{spaces.find(space => space.id === spaceId)?.title ?? t('chatSpace.name')}</span></Button>
    <InteractionCardBody item={item} onSuccess={onSuccess} />
  </article>
}
