import { useEffect, useRef, useState, type CSSProperties, type ReactNode, type Ref } from 'react'
import { Activity, CalendarClock, FolderTree, Monitor, PanelLeftClose, PanelLeftOpen, Settings } from 'lucide-react'
import { useI18n } from '@/shared/i18n'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Tabs } from '@/shared/ui/controls/Tabs'

export const DEFAULT_SIDEBAR_WIDTH = 264
const destinations = [
  { id: 'directory', icon: FolderTree },
  { id: 'status', icon: Activity },
  { id: 'environments', icon: Monitor },
  { id: 'schedules', icon: CalendarClock },
] as const
export type SidebarTab = typeof destinations[number]['id']
const minWidth = 200
const maxWidth = 480

function clampWidth(width: number) { return Math.max(minWidth, Math.min(maxWidth, width)) }

type SpaceSidebarProps = {
  fullscreen: boolean
  collapsed: boolean
  onCollapsedChange: (collapsed: boolean) => void
  tab: SidebarTab
  onTabChange: (tab: SidebarTab) => void
  storage: { key: string; initialWidth: number; expanded: ReadonlySet<string> }
  drawer: { open: boolean; close: () => void; closeRef: Ref<HTMLButtonElement> }
  spaceMenu: ReactNode
  panels: Record<SidebarTab, ReactNode>
  account: () => ReactNode
  goToSettings: () => void
}

export function SpaceSidebar({ fullscreen, collapsed, onCollapsedChange, tab, onTabChange,
  storage: { key, initialWidth, expanded },
  drawer: { open: drawerOpen, close: closeDrawer, closeRef: drawerCloseRef }, spaceMenu,
  panels, account, goToSettings }: SpaceSidebarProps) {
  const { t } = useI18n()
  const [width, setWidth] = useState(() => clampWidth(initialWidth))
  const resize = useRef<{ x: number; width: number }>(undefined)

  useEffect(() => {
    try { localStorage.setItem(key, JSON.stringify({ width, expanded: [...expanded] })) } catch { /* Keep state in memory. */ }
  }, [expanded, key, width])

  // Keep layout state but unmount sidebar controls and overlays in fullscreen.
  if (fullscreen) return null

  function setSidebarWidth(value: number) { setWidth(clampWidth(value)) }
  const footer = (rail: boolean) => <div className="space-account" data-rail={rail || undefined}>
    {account()}
    <IconButton className="space-touch" label={t('space.settings')} onClick={goToSettings}><Settings /></IconButton>
  </div>
  return <>
    {drawerOpen && <button type="button" className="space-drawer-backdrop" tabIndex={-1} aria-label={t('space.collapseSidebar')} onClick={closeDrawer} />}
    <aside className="space-sidebar" data-collapsed={collapsed || undefined} style={{ '--sidebar-width': `${width}px` } as CSSProperties}>
      <div className="space-sidebar-head">
        {spaceMenu}
        <IconButton className="space-desktop-collapse" label={t('space.collapseSidebar')} onClick={() => onCollapsedChange(true)}><PanelLeftClose /></IconButton>
        <IconButton ref={drawerCloseRef} className="space-mobile-close space-touch" label={t('space.collapseSidebar')} onClick={closeDrawer}><PanelLeftClose /></IconButton>
      </div>
      <Tabs variant="segmented" tabs={destinations.filter(({ id }) => panels[id] !== null).map(({ id, icon: Icon }) => {
        const title = t(`space.${id}`)
        return { id, label: <span className="space-tab-label" title={title}>
          <Icon aria-hidden="true" /><span>{title}</span>
        </span> }
      })} activeId={tab} onChange={next => onTabChange(next as SidebarTab)} ariaLabel={t('space.sidebar')} className="space-tabs" panelClassName="space-tab-panel">
        {panels[tab]}
      </Tabs>
      {footer(false)}
      <div className="space-side-resize" role="separator" data-ui-focus="row" aria-label={t('space.resizeSidebar')}
        aria-orientation="vertical" aria-valuemin={minWidth} aria-valuemax={maxWidth} aria-valuenow={width} tabIndex={0}
        onPointerDown={event => { if (event.button === 0) { resize.current = { x: event.clientX, width }; event.currentTarget.setPointerCapture(event.pointerId) } }}
        onPointerMove={event => { if (resize.current) setSidebarWidth(resize.current.width + event.clientX - resize.current.x) }}
        onLostPointerCapture={() => { resize.current = undefined }} onDoubleClick={() => setSidebarWidth(DEFAULT_SIDEBAR_WIDTH)}
        onKeyDown={event => { if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') { event.preventDefault(); setSidebarWidth(width + (event.key === 'ArrowLeft' ? -16 : 16)) } }} />
    </aside>
    {collapsed && <aside className="space-rail">
      <div className="space-rail-top">
        <IconButton label={t('space.expandSidebar')} onClick={() => onCollapsedChange(false)}><PanelLeftOpen /></IconButton>
      </div>
      {footer(true)}
    </aside>}
  </>
}
