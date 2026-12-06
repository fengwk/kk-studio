import { useEffect, useRef, useState, type ReactNode, type Ref } from 'react'
import { PanelLeftClose, PanelLeftOpen, Settings } from 'lucide-react'
import { useI18n } from '@/shared/i18n'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Tabs } from '@/shared/ui/controls/Tabs'

export const DEFAULT_SIDEBAR_WIDTH = 264
export type SidebarTab = 'directory' | 'status' | 'environments'
const minWidth = 200
const maxWidth = 480

function clampWidth(width: number) { return Math.max(minWidth, Math.min(maxWidth, width)) }

type ChatSpaceSidebarProps = {
  fullscreen: boolean
  collapsed: boolean
  onCollapsedChange: (collapsed: boolean) => void
  tab: SidebarTab
  onTabChange: (tab: SidebarTab) => void
  storage: { key: string; initialWidth: number; expanded: ReadonlySet<string> }
  drawer: { open: boolean; close: () => void; closeRef: Ref<HTMLButtonElement> }
  spaceMenu: ReactNode
  panels: { directory: ReactNode; status?: ReactNode; environments?: ReactNode }
  schedules?: ReactNode
  environments: ReactNode
  account: () => ReactNode
  goToSettings: () => void
  enabledTabs?: SidebarTab[]
}

export function ChatSpaceSidebar({ fullscreen, collapsed, onCollapsedChange, tab, onTabChange,
  storage: { key, initialWidth, expanded },
  drawer: { open: drawerOpen, close: closeDrawer, closeRef: drawerCloseRef }, spaceMenu,
  panels, schedules, environments, account, goToSettings, enabledTabs }: ChatSpaceSidebarProps) {
  const { t } = useI18n()
  const [width, setWidth] = useState(() => clampWidth(initialWidth))
  const resize = useRef<{ x: number; width: number }>(undefined)

  useEffect(() => {
    try { localStorage.setItem(key, JSON.stringify({ width, expanded: [...expanded] })) } catch { /* Keep state in memory. */ }
  }, [expanded, key, width])

  // Keep layout state but unmount sidebar controls and overlays in fullscreen.
  if (fullscreen) return null

  function setSidebarWidth(value: number) { setWidth(clampWidth(value)) }
  const footer = (rail: boolean) => <div className="chat-space-account" data-rail={rail || undefined}>
    {account()}
    <IconButton className="chat-space-touch" label={t('chatSpace.settings')} onClick={goToSettings}><Settings /></IconButton>
  </div>
  return <>
    {drawerOpen && <button type="button" className="chat-space-drawer-backdrop" tabIndex={-1} aria-label={t('chatSpace.collapseSidebar')} onClick={closeDrawer} />}
    <aside className="chat-space-sidebar" data-collapsed={collapsed || undefined} style={{ width }}>
      <div className="chat-space-sidebar-head">
        <img className="chat-space-brand" src={`${import.meta.env.BASE_URL}favicon.svg`} alt="" aria-hidden="true" width={20} height={20} />
        {spaceMenu}
        <IconButton className="chat-space-desktop-collapse" label={t('chatSpace.collapseSidebar')} onClick={() => onCollapsedChange(true)}><PanelLeftClose /></IconButton>
        <IconButton ref={drawerCloseRef} className="chat-space-mobile-close chat-space-touch" label={t('chatSpace.collapseSidebar')} onClick={closeDrawer}><PanelLeftClose /></IconButton>
      </div>
      <Tabs tabs={[
        { id: 'directory', label: t('chatSpace.directory') },
        ...(panels.status ? [{ id: 'status', label: t('chatSpace.status') }] : []),
        ...(panels.environments ? [{ id: 'environments', label: t('chatSpace.environments') }] : []),
      ].filter(item => !enabledTabs || enabledTabs.includes(item.id as SidebarTab))} activeId={tab} onChange={next => onTabChange(next as SidebarTab)} ariaLabel={t('chatSpace.sidebar')} className="chat-space-tabs" panelClassName="chat-space-tab-panel">
        {panels[tab]}
      </Tabs>
      {schedules}
      {environments && <div className="chat-space-environments">{environments}</div>}
      {footer(false)}
      <div className="chat-space-side-resize" role="separator" data-ui-focus="row" aria-label={t('chatSpace.resizeSidebar')}
        aria-orientation="vertical" aria-valuemin={minWidth} aria-valuemax={maxWidth} aria-valuenow={width} tabIndex={0}
        onPointerDown={event => { if (event.button === 0) { resize.current = { x: event.clientX, width }; event.currentTarget.setPointerCapture(event.pointerId) } }}
        onPointerMove={event => { if (resize.current) setSidebarWidth(resize.current.width + event.clientX - resize.current.x) }}
        onLostPointerCapture={() => { resize.current = undefined }} onDoubleClick={() => setSidebarWidth(DEFAULT_SIDEBAR_WIDTH)}
        onKeyDown={event => { if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') { event.preventDefault(); setSidebarWidth(width + (event.key === 'ArrowLeft' ? -16 : 16)) } }} />
    </aside>
    {collapsed && <aside className="chat-space-rail">
      <div className="chat-space-rail-top">
        <IconButton label={t('chatSpace.expandSidebar')} onClick={() => onCollapsedChange(false)}><PanelLeftOpen /></IconButton>
      </div>
      {footer(true)}
    </aside>}
  </>
}
