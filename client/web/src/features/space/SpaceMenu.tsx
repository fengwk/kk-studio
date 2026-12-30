import { useEffect, useRef, useState } from 'react'
import { ChevronDown, Plus, Users } from 'lucide-react'
import type { SpaceDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import '@/shared/ui/layout/list-row.css'
import { useMenuKeyboard } from '@/shared/ui/overlays/useMenuKeyboard'

export function SpaceMenu({ current, spaces, select, create, members }: {
  current: SpaceDTO
  spaces: SpaceDTO[]
  select: (id: string) => void
  create?: () => void
  members?: () => void
}) {
  const { t } = useI18n()
  const [open, setOpen] = useState(false)
  const host = useRef<HTMLDivElement>(null)
  const trigger = useRef<HTMLButtonElement>(null)
  function close() { setOpen(false) }
  useEffect(() => {
    if (!open) return
    const outside = (event: PointerEvent) => { if (event.target instanceof Node && !host.current?.contains(event.target)) close() }
    document.addEventListener('pointerdown', outside)
    return () => document.removeEventListener('pointerdown', outside)
  }, [open])
  const closeAndRestoreFocus = () => { close(); trigger.current?.focus() }
  const keyboard = useMenuKeyboard(open, key => {
    if (key === 'Tab') close()
    else closeAndRestoreFocus()
  })
  const item = (space: SpaceDTO) => <button type="button" role="menuitem" tabIndex={-1} key={space.id} data-ui-focus="row"
    aria-current={space.id === current.id || undefined}
    onClick={() => { closeAndRestoreFocus(); if (space.id !== current.id) select(space.id) }}>
    <span className="ui-list-row-label" title={space.title}>{space.title}</span>
  </button>
  return <div className="space-space-menu" ref={host}>
    <button ref={trigger} className="space-space-trigger space-touch" type="button" aria-expanded={open} aria-haspopup="menu"
      onClick={() => open ? close() : setOpen(true)}>
        <img className="space-brand" src={`${import.meta.env.BASE_URL}favicon.svg`} alt="" width={22} height={22} />
        <span className="ui-list-row-label" title={current.title}>{current.title}</span>
        <ChevronDown aria-hidden="true" />
    </button>
    {open && <div className="space-space-popup" role="menu" aria-label={t('space.spaces')} tabIndex={-1} {...keyboard}>
      {spaces.map(item)}
      {(create || members) && <div className="space-menu-actions">
        {create && <button type="button" role="menuitem" tabIndex={-1} onClick={() => { closeAndRestoreFocus(); create() }}><Plus />{t('space.newSpace')}</button>}
        {members && <button type="button" role="menuitem" tabIndex={-1} onClick={() => { closeAndRestoreFocus(); members() }}><Users />{t('space.members')}</button>}
      </div>}
    </div>}
  </div>
}
