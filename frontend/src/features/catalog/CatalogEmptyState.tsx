import { Plus, type LucideIcon } from 'lucide-react'
import { Button } from '@/shared/ui/controls/Button'
import './catalog-empty.css'

export function CatalogEmptyState({ icon: Icon, title, description, action, onCreate }: {
  icon: LucideIcon; title: string; description: string; action: string; onCreate: () => void
}) {
  return <section className="catalog-empty">
    <div className="catalog-empty-symbol" aria-hidden="true"><Icon /></div>
    <h2>{title}</h2>
    <p>{description}</p>
    <Button onClick={onCreate}><Plus aria-hidden="true" />{action}</Button>
  </section>
}
