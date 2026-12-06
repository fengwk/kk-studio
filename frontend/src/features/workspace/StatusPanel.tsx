import { useQuery } from '@tanstack/react-query'
import type { InteractionDTO } from '@/shared/api/generated/contracts'
import { request } from '@/shared/api/client'
import { useI18n } from '@/shared/i18n'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { InteractionCardBody } from '@/features/thread/runtime/interactions/InteractionCardBody'
import { InteractionOwnerSource } from '@/features/thread/runtime/interactions/InteractionOwnerSource'
import { useInteractionsController } from '@/features/thread/runtime/interactions/useInteractionsController'
import { interactionActionId, interactionIdentity } from '@/shared/lib/interactions'
import './status-panel.css'

type ActorThread = {
  threadId: string
  sessionId: string
  name: string
  headEntryId: string
  status: 'RUNNING' | 'FAILED' | 'COMPLETED'
  currentActorId: string | null
  version: number
  updatedAt: string
}

const statusRequest = request as unknown as (route: string, args: Record<string, never>) => Promise<ActorThread[]>

/** Workspace Status view. Parent owns navigation and supplies the pane-opening callback. */
export function StatusPanel({ onOpenThread }: { onOpenThread: (threadId: string, sessionId: string) => void }) {
  const { t } = useI18n()
  const threads = useQuery({
    queryKey: ['workspace', 'actor-threads'],
    queryFn: () => statusRequest('GET /api/harness/actor-threads', {}),
  })
  const interactions = useInteractionsController(null, 100)
  const actionable = interactions.items.filter(item => item.type !== 'ENVIRONMENT_WAIT')
  const waitingRoots = new Set(actionable.map(item => item.rootThreadId))
  const waiting = (threads.data ?? []).filter(thread => waitingRoots.has(thread.threadId))
  const running = (threads.data ?? []).filter(thread => thread.status === 'RUNNING' && !waitingRoots.has(thread.threadId))
  const failed = (threads.data ?? []).filter(thread => thread.status === 'FAILED' && !waitingRoots.has(thread.threadId))
  const completed = (threads.data ?? []).filter(thread => thread.status === 'COMPLETED' && !waitingRoots.has(thread.threadId))

  if (threads.isLoading) return <StateBlock title={t('workspace.statusLoading')} />
  if (threads.isError) return <StateBlock title={t('workspace.statusUnavailable')} tone="danger" />

  return <section className="workspace-status" aria-label={t('workspace.status')}>
    <section className="workspace-status-section">
      <h2>{t('workspace.waitingForMe')}</h2>
      {waiting.length === 0 && actionable.length === 0
        ? <p className="workspace-status-empty">{t('workspace.statusEmpty')}</p>
        : <>
          {waiting.map(thread => <ThreadRow key={thread.threadId} thread={thread} onOpen={onOpenThread} />)}
          {actionable.map(item => <InteractionRow key={interactionIdentity(item)} item={item} onSuccess={() => interactions.removeItem(interactionActionId(item))} />)}
          {interactions.hasMore && <button type="button" className="workspace-status-more" disabled={interactions.isFetchingMore} onClick={() => void interactions.loadMore()}>{t('workspace.loadMoreWaiting')}</button>}
        </>}
    </section>
    <StatusGroup title={t('workspace.running')} rows={running} onOpen={onOpenThread} />
    <StatusGroup title={t('workspace.failed')} rows={failed} onOpen={onOpenThread} />
    <StatusGroup title={t('workspace.completed')} rows={completed} onOpen={onOpenThread} />
  </section>
}

function StatusGroup({ title, rows, onOpen }: {
  title: string
  rows: ActorThread[]
  onOpen: (threadId: string, sessionId: string) => void
}) {
  return <section className="workspace-status-section"><h2>{title}</h2>
    {rows.map(thread => <ThreadRow key={thread.threadId} thread={thread} onOpen={onOpen} />)}
  </section>
}

function ThreadRow({ thread, onOpen }: {
  thread: ActorThread
  onOpen: (threadId: string, sessionId: string) => void
}) {
  return <button className="workspace-status-thread" type="button" onClick={() => onOpen(thread.threadId, thread.sessionId)}>
    <span>{thread.name}</span>
    <time dateTime={thread.updatedAt}>{new Date(thread.updatedAt).toLocaleString()}</time>
  </button>
}

function InteractionRow({ item, onSuccess }: { item: InteractionDTO; onSuccess: () => void }) {
  return <article className="workspace-status-interaction">
    <InteractionOwnerSource item={item} />
    <InteractionCardBody item={item} onSuccess={onSuccess} />
  </article>
}
