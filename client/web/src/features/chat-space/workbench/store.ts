import { createUuid } from '@/shared/lib/uuid'
import type { SetStateAction } from 'react'
import { reconcileBindings, sameTarget } from '../pane-bindings'
import type { PaneTarget } from '../pane-target'
import { closePane, initialPaneState, paneIds, splitPane } from '../panes/model'
import { encode, restore, type Patch, type State, type Tab, type TabApi } from './model'

export function single(target: PaneTarget = { kind: 'empty' }): State {
  const state = initialPaneState<PaneTarget>()
  state.bindings[state.focusedPaneId] = target
  return state
}

type Snapshot = { tabs: Tab[]; selected?: string; busy: boolean; loaded: boolean }

/** One instance per account. Reads may overlap, but never commit across a newer read or write. */
export class Workbench {
  private current: Snapshot = { tabs: [], busy: false, loaded: false }
  private listeners = new Set<() => void>()
  private revision = 0
  private pending = new Set<string>()
  private saving = false
  readonly visited = new Set<string>()
  private dirty = (_tab: Tab, _pane: string) => false

  constructor(private api: TabApi, readonly userId: string, private failed: () => void = () => { throw new Error('Missing workbench error handler') }) {}

  configure(failed: () => void, dirty: (tab: Tab, pane: string) => boolean) {
    this.failed = failed
    this.dirty = dirty
  }

  snapshot = () => this.current
  subscribe = (listener: () => void) => {
    this.listeners.add(listener)
    return () => { this.listeners.delete(listener) }
  }

  private publish(change: Partial<Snapshot>) {
    this.current = { ...this.current, ...change }
    if (this.current.selected) this.visited.add(this.current.selected)
    this.listeners.forEach(listener => listener())
  }

  select = (selected: string) => {
    if (this.current.tabs.some(tab => tab.id === selected)) this.publish({ selected })
  }

  private protected(old: Tab, next?: Tab) {
    return this.visited.has(old.id) && paneIds(old.state.layout).some(id => {
      const target = old.state.bindings[id]
      return target && target.kind !== 'empty' && !sameTarget(next?.state.bindings[id], target)
        && (target.kind === 'vscode' || this.dirty(old, id))
    })
  }

  private async read(released: string[] = [], preferred?: string) {
    const revision = ++this.revision
    const raw = await this.api.list()
    if (revision !== this.revision) return
    if (!Array.isArray(raw)) throw new Error('Invalid tab list')
    const { tabs: previous, selected } = this.current
    const old = new Map(previous.map(tab => [tab.id, tab]))
    const tabs = raw.map((value: unknown) => {
      const tab = restore(value, typeof value === 'object' && value && 'id' in value && typeof value.id === 'string' ? old.get(value.id) : undefined)
      const existing = old.get(tab.id)
      old.delete(tab.id)
      return existing && !released.includes(tab.id) && this.protected(existing, tab) ? { ...existing, blocked: true } : tab
    })
    if (new Set(tabs.map(tab => tab.id)).size !== tabs.length) throw new Error('Duplicate tab')
    for (const tab of old.values()) {
      if (!released.includes(tab.id) && this.protected(tab)) tabs.push({ ...tab, blocked: true })
      else this.visited.delete(tab.id)
    }
    this.publish({ tabs, loaded: true, selected: tabs.find(tab => tab.id === (preferred ?? selected))?.id ?? tabs[0]?.id })
  }

  sync = async () => {
    // Every mutation ends with a fresh read, including on CAS failure.
    if (!this.current.busy) await this.read().catch(this.failed)
    else this.reread = true
  }
  private reread = false

  private async write(operation: () => Promise<{ released?: string[]; preferred?: string } | void>) {
    if (this.current.busy) return
    ++this.revision
    this.publish({ busy: true })
    try {
      const result = await operation().catch(this.failed)
      this.reread = false
      if (result) await this.read(result.released, result.preferred).catch(this.failed)
      else this.reread = true
    } finally {
      this.publish({ busy: false })
      if (this.reread) await this.sync()
    }
  }

  private check(tab: Tab) {
    const current = this.current.tabs.find(item => item.id === tab.id)
    if (!current || current.version !== tab.version || current.blocked) throw new Error('Stale tab')
  }

  private async send(tab: Tab, change: Patch) {
    this.check(tab)
    const saved = restore(await this.api.patch(tab.id, { expectedVersion: tab.version, ...change }), tab)
    if (saved.id !== tab.id) throw new Error('Unexpected tab')
    return saved
  }

  patch = (tab: Tab, change: Patch) => this.write(async () => {
    await this.send(tab, change)
    return {}
  })
  release = (tab: Tab) => this.write(async () => ({ released: [tab.id] }))
  remove = (tabs: Tab[]) => this.write(async () => {
    // Removing from the end leaves earlier CAS versions untouched.
    for (const tab of [...tabs].sort((a, b) => b.position - a.position)) {
      this.check(tab)
      await this.api.remove(tab.id, tab.version)
      this.visited.delete(tab.id)
    }
    return { released: tabs.map(tab => tab.id) }
  })

  private async append(state: State) {
    const created = restore(await this.api.create({ layout: encode(state) }))
    this.publish({ tabs: [...this.current.tabs, { ...created, state }], selected: created.id })
    return created.id
  }
  create = (target?: PaneTarget) => this.write(async () => ({ preferred: await this.append(single(target)) }))

  move = (source: Tab, id: string, destination?: Tab) => this.write(async () => {
    this.check(source)
    const target = source.state.bindings[id]
    if (!target || destination === source) throw new Error('Invalid move')
    // There is no multi-tab transaction. Copy first; never lose the resource on conflict.
    let preferred: string
    if (destination) {
      const next = splitPane(destination.state, destination.state.focusedPaneId, 'X', () => target)
      if (next === destination.state) throw new Error('Full tab')
      const saved = await this.send(destination, { layout: encode(next) })
      saved.state.focusedPaneId = next.focusedPaneId
      this.publish({ tabs: this.current.tabs.map(item => item.id === saved.id ? saved : item) })
      preferred = destination.id
    } else preferred = await this.append(single(target.kind === 'vscode' ? { ...target, viewId: createUuid() } : target))
    const remaining = closePane(source.state, id)
    if (remaining === source.state) await this.api.remove(source.id, source.version)
    else {
      const saved = await this.send(source, { layout: encode(remaining) })
      this.publish({ tabs: this.current.tabs.map(item => item.id === source.id ? saved : item) })
    }
    return { preferred, released: remaining === source.state ? [source.id] : [] }
  })

  update(tab: Tab, action: SetStateAction<State>) {
    const current = this.current.tabs.find(item => item.id === tab.id)
    if (!current || current.version !== tab.version) return
    const previous = current.state
    const state = reconcileBindings(typeof action === 'function' ? action(previous) : action)
    if (state === previous) return
    const changed = previous.layout !== state.layout || previous.bindings !== state.bindings
    if (changed && (current.blocked || (this.current.busy && !this.saving))) return
    this.publish({ tabs: this.current.tabs.map(item => item === current ? { ...item, state } : item) })
    if (!changed) return
    this.pending.add(tab.id)
    if (this.saving) return
    this.saving = true
    void this.write(async () => {
      try {
        while (this.pending.size) {
          const [id] = this.pending
          this.pending.delete(id!)
          const latest = this.current.tabs.find(item => item.id === id)!
          const saved = await this.send(latest, { layout: encode(latest.state) })
          this.publish({ tabs: this.current.tabs.map(item => item.id === id ? { ...item, version: saved.version } : item) })
        }
      } finally {
        this.saving = false
        this.pending.clear()
      }
    })
  }
}
