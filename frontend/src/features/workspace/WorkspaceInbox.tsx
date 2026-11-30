import { useEffect, useRef, useState } from 'react'
import { queryOptions, skipToken, useQueries, useQuery, useQueryClient } from '@tanstack/react-query'
import { Inbox } from 'lucide-react'
import { request } from '@/shared/api/client'
import type { InteractionDTO, WorkspaceDTO } from '@/shared/api/generated/contracts'
import { useResourceSync } from '@/shared/app-events/useResourceSync'
import { useI18n } from '@/shared/i18n'
import { IconButton } from '@/shared/ui/controls/IconButton'
import '@/shared/ui/layout/list-row.css'
import { getThreadPlacement } from './workspace-api'

type InboxInteraction = Pick<InteractionDTO, 'rootThreadId' | 'createdAt'> & {
  source: { kind: 'WORKSPACE'; id: string; title?: string | null } | { kind: 'AGENT_TASK'; title?: string | null }
}

async function listPending(workspaceIds: string[], signal: AbortSignal) {
  const allowed = new Set(workspaceIds)
  const roots = new Map<string, InboxInteraction>()
  let cursor: string | undefined
  do {
    const page = await request('GET /api/harness/interactions', { query: { cursor, limit: 100 } }, { signal })
    for (const { type, rootThreadId, source, createdAt } of page.items) {
      if (type === 'ENVIRONMENT_WAIT') continue
      const last = roots.get(rootThreadId)
      if (last && createdAt <= last.createdAt) continue
      if (source.kind === 'WORKSPACE' && source.id && allowed.has(source.id)) {
        roots.set(rootThreadId, { rootThreadId, createdAt, source: { kind: 'WORKSPACE', id: source.id, title: source.title } })
      } else if (source.kind === 'AGENT_TASK') {
        roots.set(rootThreadId, { rootThreadId, createdAt, source: { kind: 'AGENT_TASK', title: source.title } })
      }
    }
    cursor = page.nextCursor ?? undefined
  } while (cursor)
  return [...roots.values()].sort((a, b) => Number(b.source.kind === 'WORKSPACE') - Number(a.source.kind === 'WORKSPACE') || b.createdAt - a.createdAt)
}

export function WorkspaceInbox({ userId, spaces, onOpen }: {
  userId: string; spaces: Pick<WorkspaceDTO, 'id'>[]; onOpen: (workspaceId: string, threadId: string) => void
}) {
  const { t } = useI18n()
  const client = useQueryClient()
  // Membership changes retire the old Inbox rows and in-flight reads, not just their links.
  const workspaceIds = spaces.map(space => space.id).sort()
  const queryKey = ['workspace-inbox', userId, workspaceIds]
  const pending = useQuery({ queryKey, queryFn: ({ signal }) => listPending(workspaceIds, signal), gcTime: 0 })
  useResourceSync({ kind: 'interactions' }, { sync: async () => {
    await client.cancelQueries({ queryKey, exact: true })
    await client.invalidateQueries({ queryKey, exact: true })
  }, syncOn: name => name === 'changed' })
  const [open, setOpen] = useState(false)
  const host = useRef<HTMLDivElement>(null)
  const trigger = useRef<HTMLButtonElement>(null)
  const popup = useRef<HTMLDivElement>(null)
  const items = pending.data ?? []
  const placements = useQueries({ queries: (open ? items : []).map(({ source, rootThreadId }) => queryOptions({
    queryKey: [...queryKey, 'placement', rootThreadId],
    queryFn: source.kind === 'WORKSPACE'
      ? ({ signal }: { signal: AbortSignal }) => getThreadPlacement(source.id, rootThreadId, signal)
      : skipToken,
    gcTime: 0,
  })) })
  useEffect(() => {
    if (!open) return
    popup.current?.focus()
    const dismiss = (event: PointerEvent) => {
      if (event.target instanceof Node && !host.current?.contains(event.target)) setOpen(false)
    }
    document.addEventListener('pointerdown', dismiss)
    return () => document.removeEventListener('pointerdown', dismiss)
  }, [open])
  return <div ref={host} className="workspace-inbox">
    <span className="workspace-inbox-anchor">
      <IconButton ref={trigger} className="workspace-touch" label={t('workspace.inbox')} aria-expanded={open}
        onClick={() => setOpen(!open)}><Inbox />{items.length > 0 && <span className="workspace-inbox-count">{items.length}</span>}</IconButton>
    </span>
    {open && <div ref={popup} tabIndex={-1} role="region" aria-label={t('workspace.inbox')} className="workspace-inbox-popup"
      onKeyDown={event => {
        if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); setOpen(false); trigger.current?.focus() }
      }}>
      {!items.length && <p>{t(pending.isError ? 'shared.requestFailed' : pending.isPending ? 'workspace.loading' : 'workspace.inboxEmpty')}</p>}
      {items.map((item, index) => {
        const label = item.source.title || t('workspace.inboxBackground')
        const thread = placements[index]?.data
        return <button className="workspace-inbox-row" type="button" key={item.rootThreadId} data-ui-focus="row"
          disabled={item.source.kind !== 'WORKSPACE'} onClick={() => {
            if (item.source.kind !== 'WORKSPACE') return
            setOpen(false); trigger.current?.focus(); onOpen(item.source.id, item.rootThreadId)
          }}>
          <span className="ui-list-row-label" title={thread?.title}>{thread?.title || t('pane.thread')}</span>
          <span className="ui-list-row-label" title={label}>{label}</span>
        </button>
      })}
    </div>}
  </div>
}
