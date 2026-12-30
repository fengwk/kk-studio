import type { Route } from '@playwright/test'
import { expect } from './fixture'

// The production thread route opens and rebinds tabs, persisted across page loads.
export function threadWorkbenchTabs() {
  const tabs: Array<{ id: string; layout: unknown; title: string | null; version: string; position: number }> = []
  let nextId = 1
  return (route: Route) => {
    const request = route.request()
    const { pathname, searchParams } = new URL(request.url())
    if (pathname === '/api/workbench/tabs') {
      if (request.method() === 'GET') return route.fulfill({ json: tabs })
      expect(request.method()).toBe('POST')
      const { layout, title } = request.postDataJSON()
      const tab = { id: String(nextId++), layout, title: title ?? null, version: '1', position: tabs.length }
      tabs.push(tab)
      return route.fulfill({ json: tab })
    }
    const tab = tabs.find(item => pathname === `/api/workbench/tabs/${item.id}`)!
    expect(tab).toBeDefined()
    if (request.method() === 'DELETE') {
      expect(searchParams.get('expectedVersion')).toBe(tab.version)
      tabs.splice(tab.position, 1)
      tabs.forEach((item, position) => {
        if (item.position !== position) {
          item.position = position
          item.version = String(Number(item.version) + 1)
        }
      })
      return route.fulfill({ status: 204 })
    }
    expect(request.method()).toBe('PATCH')
    const body = request.postDataJSON()
    expect(body.expectedVersion).toBe(tab.version)
    if ('layout' in body) tab.layout = body.layout
    if ('title' in body) tab.title = body.title
    tab.version = String(Number(tab.version) + 1)
    return route.fulfill({ json: tab })
  }
}
