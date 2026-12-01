import { useEffect, useRef, useState } from 'react'
import { queryOptions, skipToken, useQueries } from '@tanstack/react-query'
import { Inbox } from 'lucide-react'
import type { WorkspaceDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { IconButton } from '@/shared/ui/controls/IconButton'
import '@/shared/ui/layout/list-row.css'
import { getThreadPlacement } from './workspace-api'
import { useWorkspaceInboxState, type WorkspaceInboxState } from './workspace-inbox-query'

export function WorkspaceInbox({ userId, spaces, onOpen, state }: {
  userId: string; spaces: Pick<WorkspaceDTO, 'id'>[]; onOpen: (workspaceId: string, threadId: string) => void; state?: WorkspaceInboxState
}) {
  return state
    ? <WorkspaceInboxView state={state} onOpen={onOpen} />
    : <StandaloneWorkspaceInbox userId={userId} spaces={spaces} onOpen={onOpen} />
}

function StandaloneWorkspaceInbox({ userId, spaces, onOpen }: {
  userId: string; spaces: Pick<WorkspaceDTO, 'id'>[]; onOpen: (workspaceId: string, threadId: string) => void
}) {
  return <WorkspaceInboxView state={useWorkspaceInboxState(userId, spaces)} onOpen={onOpen} />
}

function WorkspaceInboxView({ state: { queryKey, pending }, onOpen }: {
  state: WorkspaceInboxState; onOpen: (workspaceId: string, threadId: string) => void
}) {
  const { t } = useI18n()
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
