import { describe, expect, it, vi } from 'vitest'
import { consumeFreshView } from '../pane-target'
import { splitPane } from '../panes/model'
import { Workbench } from './store'
import { encode, restore, type TabApi } from './model'

const paneId = 'abc00000-0000-4000-8000-000000000001'
const layout = { layout: { paneId }, bindings: { [paneId]: { kind: 'vscode', environmentId: '42', directory: '/src' } } }
const tab = { id: '1', version: '1', position: 0, title: null, layout }
function fixture() {
  const api: TabApi = { list: vi.fn(async () => [tab]), create: vi.fn(), patch: vi.fn(), remove: vi.fn() }
  const error = vi.fn()
  const store = new Workbench(api, '101', error)
  return { api, error, store }
}

describe('account workbench', () => {
  it('restores local IDE identities and never sends them or focus', () => {
    const first = restore(tab)
    expect(restore(tab).state).not.toEqual(first.state)
    expect(encode(first.state)).toEqual(layout)
    const target = first.state.bindings[paneId]
    if (target?.kind !== 'vscode') throw new Error('Missing IDE binding')
    expect(consumeFreshView({ ...target })).toBeUndefined()
    expect(consumeFreshView(target)).toEqual({ directory: '/src' })
    const synced = restore(tab, first)
    expect(synced.state).toEqual(first.state)
    expect(synced.state.bindings[paneId]).toBe(target)
    expect(consumeFreshView(target)).toBeUndefined()
    expect(() => restore({ ...tab, layout: { ...layout, bindings: first.state.bindings } })).toThrow()
    expect(() => restore({ ...tab, layout: first.state })).toThrow()
    expect(() => restore({ ...tab, layout: { ...layout, bindings: {} } })).toThrow()
  })
  it('uses the displayed version and reloads instead of replaying conflicting writes', async () => {
    const { store, api, error } = fixture()
    await store.sync()
    const active = store.snapshot().tabs[0]!
    vi.mocked(api.patch).mockRejectedValueOnce(new Error('conflict'))
    vi.mocked(api.list).mockResolvedValueOnce([{ ...tab, version: '3', title: 'remote' }])
    await store.patch(active, { title: 'mine' })
    expect(api.patch).toHaveBeenCalledWith('1', { expectedVersion: '1', title: 'mine' })
    expect(api.patch).toHaveBeenCalledTimes(1)
    expect(error).toHaveBeenCalledOnce()
    expect(store.snapshot().tabs[0]?.title).toBe('remote')
  })
  it('ignores stale reads and keeps local selection when another device reorders tabs', async () => {
    const { store, api } = fixture()
    const other = { ...tab, id: '2', position: 1 }
    vi.mocked(api.list).mockResolvedValueOnce([tab, other])
    await store.sync()
    store.select('2')
    let resolve!: (value: unknown) => void
    const delayed = new Promise<unknown>(done => { resolve = done })
    vi.mocked(api.list).mockReturnValueOnce(delayed).mockResolvedValueOnce([
      { ...other, position: 0, version: '2' }, { ...tab, position: 1, version: '2' },
    ])
    const old = store.sync()
    await store.sync()
    resolve([])
    await old
    expect(store.snapshot().selected).toBe('2')
    expect(store.snapshot().tabs.map(item => item.id)).toEqual(['2', '1'])
    expect(api.patch).not.toHaveBeenCalled()
  })
  it('keeps focus local and defers a remote replacement of an unsent thread', async () => {
    const { store, api, error } = fixture()
    const state = splitPane(restore(tab).state, paneId, 'X', () => ({ kind: 'thread' as const, threadId: '8' }))
    vi.mocked(api.list).mockResolvedValueOnce([{ ...tab, layout: encode(state) }])
    await store.sync()
    const current = store.snapshot().tabs[0]!
    store.update(current, previous => ({ ...previous, focusedPaneId: state.focusedPaneId }))
    expect(api.patch).not.toHaveBeenCalled()
    store.configure(error, (_, id) => id === state.focusedPaneId)
    await store.sync()
    expect(store.snapshot().tabs[0]).toMatchObject({ blocked: true, state: { focusedPaneId: state.focusedPaneId } })
  })
  it('copies before deleting and never deletes the source when the destination conflicts', async () => {
    const { store, api, error } = fixture()
    vi.mocked(api.list).mockResolvedValue([tab, { ...tab, id: '2', position: 1 }])
    await store.sync()
    const [source, destination] = store.snapshot().tabs
    vi.mocked(api.patch).mockRejectedValueOnce(new Error('conflict'))
    await store.move(source!, paneId, destination)
    expect(error).toHaveBeenCalledOnce()
    expect(api.remove).not.toHaveBeenCalled()
    expect(api.patch).toHaveBeenCalledWith('2', expect.objectContaining({ expectedVersion: '1' }))
  })
  it('retains protected content after remote deletion until explicitly released', async () => {
    const { store, api } = fixture()
    await store.sync()
    vi.mocked(api.list).mockResolvedValue([])
    await store.sync()
    expect(store.snapshot().tabs[0]?.blocked).toBe(true)
    await store.release(store.snapshot().tabs[0]!)
    expect(store.snapshot().tabs).toEqual([])
    expect(api.remove).not.toHaveBeenCalled()
  })
})
