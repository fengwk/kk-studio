import { expect, type Page } from './fixture'
import type { Patch } from '@/features/chat-space/workbench/model'

export async function mockTabs(page: Page) {
  const tabs: { id: string; title: string | null; layout: NonNullable<Patch['layout']>; position: number; version: string }[] = []
  let nextId = 1
  function reindex() {
    tabs.forEach((tab, position) => {
      if (tab.position !== position) {
        tab.position = position
        tab.version = String(Number(tab.version) + 1)
      }
    })
  }
  await page.context().route('**/api/workbench/tabs**', route => {
    const request = route.request()
    if (request.method() === 'GET') return route.fulfill({ json: tabs })
    const url = new URL(request.url())
    const index = tabs.findIndex(tab => url.pathname.endsWith(`/${tab.id}`))
    if (request.method() === 'DELETE') {
      expect(url.searchParams.get('expectedVersion')).toBe(tabs[index]!.version)
      tabs.splice(index, 1)
      reindex()
      return route.fulfill({ status: 204 })
    }
    const body = request.postDataJSON()
    if (body.layout) expect(Object.keys(body.layout).sort()).toEqual(['bindings', 'layout'])
    if (request.method() === 'POST') {
      const tab = { id: String(nextId++), title: body.title ?? null, layout: body.layout, position: tabs.length, version: '1' }
      tabs.push(tab)
      return route.fulfill({ json: tab })
    }
    expect(request.method()).toBe('PATCH')
    const tab = tabs[index]!
    expect(body.expectedVersion).toBe(tab.version)
    if ('position' in body) {
      tabs.splice(index, 1)
      tabs.splice(body.position, 0, tab)
      tab.position = body.position
      reindex()
    }
    if ('title' in body) tab.title = body.title
    if ('layout' in body) tab.layout = body.layout
    tab.version = String(Number(tab.version) + 1)
    return route.fulfill({ json: tab })
  })
  return tabs
}
