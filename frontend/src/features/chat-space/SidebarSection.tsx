import { useId, useState, type ReactNode } from 'react'
import { ChevronRight } from 'lucide-react'
import './sidebar-sections.css'

/** An expanded section takes the space between its header and the next section. */
export function SidebarSection({ title, count, defaultOpen = true, children }: {
  title: string
  count?: number
  defaultOpen?: boolean
  children: ReactNode
}) {
  const id = useId()
  const [open, setOpen] = useState(defaultOpen)
  return <section className="chat-space-section" data-open={open || undefined}>
    <div className="chat-space-section-bar">
      <h2>
        <button type="button" className="chat-space-section-toggle" aria-expanded={open}
          aria-controls={id} data-ui-focus="row" onClick={() => setOpen(previous => !previous)}>
          <ChevronRight aria-hidden="true" />
          <span>{title}</span>
          {count != null && <small aria-hidden="true">{count}</small>}
        </button>
      </h2>
    </div>
    <div id={id} className="chat-space-section-body" hidden={!open}>{children}</div>
  </section>
}
