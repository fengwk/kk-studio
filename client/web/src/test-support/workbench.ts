import { vi } from 'vitest'
import { tabApi } from '@/features/chat-space/workbench/api'
import type { Patch } from '@/features/chat-space/workbench/model'

export function mockTabs(...layouts: NonNullable<Patch['layout']>[]) {
  const tabs = layouts.map((layout, position) => ({ id: String(position + 1), position, title: null, version: '0', layout }))
  vi.spyOn(tabApi, 'list').mockImplementation(async () => tabs)
  vi.spyOn(tabApi, 'create').mockImplementation(async ({ layout }) => {
    const tab = { id: String(tabs.length + 1), position: tabs.length, title: null, version: '0', layout }
    tabs.push(tab)
    return tab
  })
  vi.spyOn(tabApi, 'patch').mockImplementation(async (id, { expectedVersion, layout }) => {
    const tab = tabs.find(item => item.id === id)
    if (!tab || tab.version !== expectedVersion) throw new Error('Unexpected tab version')
    const updated = { ...tab, layout: layout ?? tab.layout, version: String(Number(tab.version) + 1) }
    tabs[tab.position] = updated
    return updated
  })
  return tabs
}
