import type { ReactNode } from 'react'
import './page-heading.css'

/** A page title with an optional result count and actions; the page owns their behavior. */
export function PageHeading({ title, count, children }: { title: string; count?: number; children?: ReactNode }) {
  return <header className="page-heading">
    <h1>{title}{count !== undefined && <> <span>{count}</span></>}</h1>
    {children && <div className="page-heading-actions">{children}</div>}
  </header>
}
