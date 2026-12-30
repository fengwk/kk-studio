import { Ellipsis, Plus, X } from 'lucide-react'
import { useEffect, useRef, useState } from 'react'
import { useI18n } from '@/shared/i18n'
import { Menu } from '@/shared/ui/overlays/Menu'
import { MAX_PANES, paneIds } from '../panes/model'
import type { Tab } from './model'
import type { Workbench } from './store'
import './tabs.css'

type Props = {
  store: Workbench
  close: (tabs: Tab[]) => void
  move: (destination?: Tab) => void
}

export function TabBar({ store, close, move }: Props) {
  const { t } = useI18n()
  const { tabs, selected, loaded, busy } = store.snapshot()
  const active = tabs.find(tab => tab.id === selected)
  const others = tabs.filter(tab => tab !== active)
  const [editing, edit] = useState<string>()
  const [menu, setMenu] = useState<HTMLButtonElement>()
  useEffect(() => {
    if (!menu) return
    const outside = (event: PointerEvent) => {
      if (event.target instanceof Node && !menu.parentElement?.contains(event.target)) setMenu(undefined)
    }
    document.addEventListener('pointerdown', outside)
    return () => document.removeEventListener('pointerdown', outside)
  }, [menu])
  const list = useRef<HTMLDivElement>(null)
  const drag = useRef<Tab | null>(null)
  const label = (tab: Tab) => tab.title ?? t('tabs.name', { number: tabs.indexOf(tab) + 1 })
  useEffect(() => {
    list.current?.querySelector('[aria-selected=true]')?.scrollIntoView?.({ inline: 'nearest', block: 'nearest' })
    edit(undefined)
    setMenu(undefined)
  }, [selected])
  function reorder(tab: Tab, index: number) {
    const destination = tabs[index]
    if (!busy && !tab.blocked && destination && !destination.blocked && destination !== tab) {
      void store.patch(tab, { position: destination.position })
    }
  }
  return <>
    <div className="ws-tabs" ref={list} role="tablist" aria-label={t('tabs.list')}>
      {tabs.map((tab, index) => tab.id === editing
        ? <input key={tab.id} autoFocus aria-label={t('tabs.rename')} defaultValue={tab.title ?? ''}
          onBlur={() => edit(undefined)} onKeyDown={event => {
            if (event.nativeEvent.isComposing) return
            if (event.key === 'Escape') edit(undefined)
            if (event.key === 'Enter') {
              void store.patch(tab, { title: event.currentTarget.value.trim() || null })
              edit(undefined)
            }
          }} />
        : <button key={tab.id} type="button" role="tab" title={label(tab)} aria-selected={tab === active}
          draggable={!busy && !tab.blocked} tabIndex={tab === active ? 0 : -1}
          onDragStart={event => { drag.current = tab; event.dataTransfer.setData('text/plain', label(tab)) }}
          onDragOver={event => { if (drag.current) event.preventDefault() }} onDragEnd={() => { drag.current = null }}
          onDrop={event => { event.preventDefault(); if (drag.current) reorder(drag.current, index) }}
          onClick={() => store.select(tab.id)} onDoubleClick={() => { if (!tab.blocked && !busy) edit(tab.id) }}
          onKeyDown={event => {
            const { key } = event
            if (key === 'Delete' && !busy) close([tab])
            if (key === 'F2' && !busy && !tab.blocked) edit(tab.id)
            if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(key)) return
            event.preventDefault()
            const next = key === 'Home' ? 0 : key === 'End' ? tabs.length - 1 : index + (key === 'ArrowLeft' ? -1 : 1)
            if (event.shiftKey) reorder(tab, next)
            else if (tabs[next]) {
              store.select(tabs[next].id)
              list.current?.querySelectorAll('button')[next]?.focus()
            }
          }}>{label(tab)}</button>)}
    </div>
    {active?.blocked && <button type="button" disabled={busy} onClick={() => close([active])}>{t('tabs.remote')}</button>}
    {active && !active.blocked && <>
      <div className="ws-tab-menu">
        <button type="button" aria-label={t('tabs.actions')} disabled={busy} aria-haspopup="menu" aria-expanded={!!menu}
          onClick={event => setMenu(menu ? undefined : event.currentTarget)}><Ellipsis aria-hidden="true" /></button>
        {menu && <Menu placement="below-end" returnFocusTo={menu} onClose={() => setMenu(undefined)} items={[
          { label: t('tabs.rename'), onSelect: () => edit(active.id) },
          { label: t('tabs.others'), disabled: !others.length || others.some(tab => tab.blocked), onSelect: () => close(others) },
          { label: `${t('tabs.move')} ${t('tabs.create')}`, onSelect: () => move() },
          ...others.map(tab => ({
            label: `${t('tabs.move')} ${tabs.indexOf(tab) + 1}. ${label(tab)}`,
            disabled: tab.blocked || paneIds(tab.state.layout).length >= MAX_PANES, onSelect: () => move(tab),
          })),
        ]} />}
      </div>
      <button type="button" disabled={busy} aria-label={t('tabs.close')} onClick={() => close([active])}><X /></button>
    </>}
    {loaded ? <button type="button" disabled={busy} aria-label={t('tabs.create')} onClick={() => void store.create()}><Plus />{!active && t('tabs.create')}</button>
      : <button type="button" onClick={() => void store.sync()}>{t('tabs.reload')}</button>}
  </>
}
