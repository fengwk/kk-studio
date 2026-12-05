import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState, type CSSProperties, type KeyboardEvent } from 'react'
import { AlertCircle, ChevronRight, Clock, Folder, MessageCircle, MoreHorizontal, Palette, Plus } from 'lucide-react'
import { createUuid } from '@/shared/lib/uuid'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { LoadingSpinner } from '@/shared/ui/feedback/LoadingSpinner'
import '@/shared/ui/layout/list-row.css'
import { TextInput } from '@/shared/ui/controls/TextInput'
import { Menu, type MenuItem } from '@/shared/ui/overlays/Menu'
import { canMovePointerFocus, usePointerFocusTracking } from './pointer-focus-guard'
import { groupThreads, resolveTreeDrop, threadStates, visibleRows, type TreeDrop, type TreeRow } from './resource-tree'
import type { WorkspaceThreadState } from '@/shared/api/generated/contracts'

import { freezeTreeCreation, isCreateRejected, type TreeCreation } from './workspace-action-retry'
import { bindTreeDrag } from './tree-drag'

function RowIcon({ row }: { row: TreeRow }) {
  if (row.kind === 'folder') return <Folder aria-hidden="true" />
  if (row.kind === 'canvas') return <Palette aria-hidden="true" />
  if (row.kind === 'session') return <MessageCircle aria-hidden="true" />
  if (row.kind !== 'thread') return null
  if (row.thread.state === 'RUNNING') return <LoadingSpinner size={14} decorative className="ui-list-row-running" data-thread-state="RUNNING" />
  const Icon = row.thread.state === 'WAITING' ? Clock : AlertCircle
  return row.thread.state !== 'IDLE' && <Icon aria-hidden="true" data-thread-state={row.thread.state} />
}

const stateLabels = {
  NEEDS_YOU: 'workspace.needsYou', RUNNING: 'workspace.running', WAITING: 'workspace.waiting',
  FAILED: 'workspace.failed', IDLE: 'workspace.idle',
} as const

export function WorkspaceStatus({ index, open }: { index: ReadonlyMap<string, TreeRow>; open: (row: TreeRow, anchor: HTMLElement) => void }) {
  const { t } = useI18n()
  const baseId = useId().replace(/[^a-zA-Z0-9_-]/gu, '')
  const [collapsed, setCollapsed] = useState<ReadonlySet<WorkspaceThreadState>>(() => new Set())
  const groups = groupThreads(index.values())

  function toggleGroup(state: WorkspaceThreadState) {
    setCollapsed(previous => {
      const next = new Set(previous)
      if (next.has(state)) next.delete(state)
      else next.add(state)
      return next
    })
  }

  return <div className="workspace-tree">{threadStates.map(state => {
    const rows = groups.get(state) ?? []
    if (!rows.length) return null
    const expanded = !collapsed.has(state)
    const groupId = `${baseId}-${state}`
    return <section key={state} className="workspace-status-group">
      <h3>
        <button type="button" className="workspace-status-group-toggle" data-ui-focus="row"
          aria-expanded={expanded} aria-controls={groupId} onClick={() => toggleGroup(state)}>
          <span className="workspace-row-chevron" aria-hidden="true"><ChevronRight /></span>
          <span>{t(stateLabels[state])}</span>
        </button>
      </h3>
      {expanded && <div id={groupId}>
        {rows.map(row => {
          const session = row.parentId == null ? undefined : index.get(row.parentId)
          return <button key={row.id} type="button" className="workspace-status-row ui-list-row" data-ui-focus="row"
            onClick={event => open(row, event.currentTarget)}>
            <RowIcon row={row} />
            <span className="ui-list-row-label" title={row.name}>{row.name}</span>
            {session && <> <span className="workspace-status-session ui-list-row-label" title={session.name}>{session.name}</span></>}
          </button>
        })}
      </div>}
    </section>
  })}</div>
}

export function WorkspaceTree({
  roots,
  index,
  expanded,
  toggle,
  open,
  create,
  treeVersion,
  createDirectory,
  rename,
  remove,
  move,
  selectedId,
  onSelect,
  reveal,
  onRevealHandled,
  focusRequest,
  onFocusRequestHandled,
}: {
  roots: TreeRow[]
  index: ReadonlyMap<string, TreeRow>
  expanded: ReadonlySet<string>
  toggle: (id: string, force?: boolean) => void
  open: (row: TreeRow, anchor: HTMLElement) => void
  create: (kind: 'canvas', parentId: string) => void
  treeVersion: string
  createDirectory: (request: TreeCreation<string | undefined>) => Promise<string>
  rename: (row: TreeRow, name: string) => Promise<void>
  remove: (row: TreeRow) => void
  move: (row: TreeRow, drop: TreeDrop) => void
  selectedId?: string
  onSelect?: (id: string, userInitiated: boolean) => void
  reveal?: { id: string; token: number } | null
  onRevealHandled?: (token: number) => void
  focusRequest?: number | null
  onFocusRequestHandled?: (token: number) => void
}) {
  const { t } = useI18n()
  usePointerFocusTracking()
  const [filter, setFilter] = useState('')
  const [localSelection, setLocalSelection] = useState('')
  const selection = selectedId ?? localSelection
  const select = useCallback((id: string, userInitiated: boolean) => {
    if (selectedId === undefined) setLocalSelection(id)
    onSelect?.(id, userInitiated)
  }, [onSelect, selectedId])
  const [menu, setMenu] = useState<{ id: string; anchor: HTMLElement }>()
  const [editing, setEditing] = useState<{ id: string; value: string; error?: string; pending?: boolean; newFolder?: { parentId?: string; frozen?: TreeCreation<string | undefined> } }>()
  const list = useRef<HTMLDivElement>(null)
  const inlineForm = useRef<HTMLFormElement>(null)
  const createButton = useRef<HTMLButtonElement>(null)
  const suppressUserFocusRef = useRef(false)
  const keyboardNavFocusRef = useRef(false)
  const pointerInsideRef = useRef(false)
  const pendingFocusRef = useRef<{ rowId?: string } | null>(null)
  const handledRevealRef = useRef(0)
  const handledFocusRequestRef = useRef(0)
  const rows = visibleRows(roots, expanded, filter)
  if (editing?.newFolder) {
    const parentId = editing.newFolder.parentId ?? null
    const parent = parentId ? index.get(parentId) : undefined
    let at = parent ? rows.findIndex(row => row.id === parent.id) + 1 : rows.length
    if (parent) while (at < rows.length && rows[at]!.level > parent.level) at++
    rows.splice(at, 0, { kind: 'folder', id: editing.id, name: t('workspace.newFolder'), parentId, level: parent ? parent.level + 1 : 1, children: [] })
  }
  const selected = rows.find(row => row.id === selection) ?? rows[0]
  useEffect(() => {
    const element = list.current
    if (!element || filter.trim() || editing) return
    return bindTreeDrag(element, {
      resolve: (source, target, y) => resolveTreeDrop(roots, index, source, target, y),
      move: (id, drop) => { const row = index.get(id); if (row) { select(id, true); move(row, drop) } },
    })
  }, [editing, filter, index, move, roots, select])
  useEffect(() => {
    if (!menu) return
    const dismiss = (event: PointerEvent) => {
      if (event.target instanceof Element && !event.target.closest('.workspace-row-menu')) setMenu(undefined)
    }
    document.addEventListener('pointerdown', dismiss)
    return () => document.removeEventListener('pointerdown', dismiss)
  }, [menu])
  const canDismissNewFolder = Boolean(editing?.newFolder && !editing.pending && !editing.newFolder.frozen)
  useEffect(() => {
    if (!canDismissNewFolder) return
    let startedInside = false
    let clearTimer: ReturnType<typeof setTimeout> | undefined
    const insideForm = (target: EventTarget | null) =>
      target instanceof Node && Boolean(inlineForm.current?.contains(target))
    const onPointerDown = (event: PointerEvent) => {
      if (!(event.target instanceof Node)) return
      if (clearTimer !== undefined) { clearTimeout(clearTimer); clearTimer = undefined }
      if (insideForm(event.target)) { startedInside = true; return }
      startedInside = false
      setEditing(undefined)
    }
    const onMouseDown = (event: MouseEvent) => {
      if (startedInside || !(event.target instanceof Node) || insideForm(event.target)) return
      setEditing(undefined)
    }
    const onPointerEnd = () => {
      if (!startedInside) return
      if (clearTimer !== undefined) clearTimeout(clearTimer)
      clearTimer = setTimeout(() => { startedInside = false; clearTimer = undefined }, 0)
    }
    const onClick = (event: MouseEvent) => {
      if (startedInside) {
        startedInside = false
        if (clearTimer !== undefined) { clearTimeout(clearTimer); clearTimer = undefined }
        return
      }
      if (event.target instanceof Node && !insideForm(event.target)) setEditing(undefined)
    }
    document.addEventListener('pointerdown', onPointerDown, true)
    document.addEventListener('mousedown', onMouseDown, true)
    document.addEventListener('pointerup', onPointerEnd, true)
    document.addEventListener('pointercancel', onPointerEnd, true)
    document.addEventListener('click', onClick, true)
    return () => {
      if (clearTimer !== undefined) clearTimeout(clearTimer)
      document.removeEventListener('pointerdown', onPointerDown, true)
      document.removeEventListener('mousedown', onMouseDown, true)
      document.removeEventListener('pointerup', onPointerEnd, true)
      document.removeEventListener('pointercancel', onPointerEnd, true)
      document.removeEventListener('click', onClick, true)
    }
  }, [canDismissNewFolder])

  useLayoutEffect(() => {
    if (!reveal || handledRevealRef.current === reveal.token) return
    if (!index.has(reveal.id)) {
      handledRevealRef.current = reveal.token
      onRevealHandled?.(reveal.token)
      return
    }
    const rowEl = list.current?.querySelector<HTMLElement>(`[data-tree-row="${CSS.escape(reveal.id)}"]`)
    if (!rowEl) return
    handledRevealRef.current = reveal.token
    rowEl.scrollIntoView?.({ block: 'nearest' })
    onRevealHandled?.(reveal.token)
  }, [index, onRevealHandled, reveal, rows])

  useLayoutEffect(() => {
    if (!focusRequest || handledFocusRequestRef.current === focusRequest) return
    if (rows.length === 0 && filter.trim()) {
      setFilter('')
      return
    }
    handledFocusRequestRef.current = focusRequest
    const target = rows.find(row => row.id === selection) ?? rows[0]
    if (target) {
      const rowEl = list.current?.querySelector<HTMLElement>(`[data-tree-row="${CSS.escape(target.id)}"]`)
      if (rowEl) {
        if (selection !== target.id) select(target.id, false)
        rowEl.scrollIntoView?.({ block: 'nearest' })
        suppressUserFocusRef.current = true
        try {
          rowEl.focus({ preventScroll: true })
        } finally {
          suppressUserFocusRef.current = false
        }
      }
    }
    onFocusRequestHandled?.(focusRequest)
  }, [filter, focusRequest, onFocusRequestHandled, rows, select, selection])

  const focus = useCallback((id: string, userInitiated = true, preventScroll = false) => {
    select(id, userInitiated)
    const rowEl = list.current?.querySelector<HTMLElement>(`[data-tree-row="${CSS.escape(id)}"]`)
    if (!rowEl) return
    if (!preventScroll) rowEl.scrollIntoView?.({ block: 'nearest' })
    if (userInitiated) keyboardNavFocusRef.current = true
    else suppressUserFocusRef.current = true
    try {
      rowEl.focus(preventScroll ? { preventScroll: true } : undefined)
    } finally {
      keyboardNavFocusRef.current = false
      suppressUserFocusRef.current = false
    }
  }, [select])

  useLayoutEffect(() => {
    if (editing) {
      pendingFocusRef.current = null
      return
    }
    const pending = pendingFocusRef.current
    if (!pending) return
    pendingFocusRef.current = null
    if (document.activeElement !== document.body) return
    if (pending.rowId) focus(pending.rowId)
    else createButton.current?.focus()
  }, [editing, focus])

  function finishEdit(form: HTMLFormElement | null, rowId?: string) {
    if (!form || form !== inlineForm.current) return
    const active = document.activeElement
    if (active === document.body || form.contains(active)) {
      pendingFocusRef.current = rowId ? { rowId } : {}
    }
    setEditing(undefined)
  }
  function activate(row: TreeRow, anchor: HTMLElement) {
    if (row.kind === 'folder' || row.children.length) toggle(row.id)
    else if (row.kind !== 'session') open(row, anchor)
  }
  const editorLocked = Boolean(editing?.pending || editing?.newFolder?.frozen)
  function startCreate(parentId?: string) {
    if (editorLocked) return
    setFilter('')
    if (parentId) toggle(parentId, true)
    setEditing({ id: createUuid(), value: '', newFolder: { parentId } })
  }
  function startRename(row: TreeRow) { if (!editorLocked && row.kind !== 'session') setEditing({ id: row.id, value: row.name }) }
  function keys(event: KeyboardEvent<HTMLDivElement>, row: TreeRow) {
    if (editing?.newFolder && row.id === editing.id) return
    if (event.target !== event.currentTarget || event.altKey || event.ctrlKey || event.metaKey || event.nativeEvent.isComposing) return
    const i = rows.indexOf(row)
    const parent = row.parentId && rows.find(candidate => candidate.id === row.parentId)
    const child = rows[i + 1]?.parentId === row.id ? rows[i + 1] : undefined
    switch (event.key) {
      case 'j': case 'ArrowDown': focus(rows[i + 1]?.id ?? row.id); break
      case 'k': case 'ArrowUp': focus(rows[i - 1]?.id ?? row.id); break
      case 'Home': focus(rows[0]!.id); break
      case 'End': focus(rows.at(-1)!.id); break
      case 'h': case 'ArrowLeft':
        if (child && !filter.trim()) toggle(row.id, false)
        else if (parent) focus(parent.id)
        break
      case 'l': case 'ArrowRight':
        if (child) focus(child.id)
        else if (row.children.length) toggle(row.id, true)
        break
      case 'Enter': case ' ': activate(row, event.currentTarget); break
      case 'r': case 'F2': startRename(row); break
      case 'd': case 'Delete': if (row.kind !== 'session') remove(row); break
      case 'ContextMenu': case 'F10': {
        if (event.key === 'F10' && !event.shiftKey) return
        const anchor = event.currentTarget.querySelector('button')
        if (anchor) setMenu({ id: row.id, anchor })
        break
      }
      default: return
    }
    event.preventDefault()
    event.stopPropagation()
  }
  function menuItems(row: TreeRow): MenuItem[] {
    return [
      ...(row.kind === 'folder' ? ([['canvas', 'workspace.newCanvas'], ['folder', 'workspace.newFolder']] as const)
        .map(([kind, label]) => ({ label: t(label), disabled: kind === 'folder' && editorLocked, onSelect: () => { if (kind === 'folder') startCreate(row.id); else { setFilter(''); create(kind, row.id) } } })) : []),
      { label: t('workspace.rename'), disabled: editorLocked, onSelect: () => startRename(row) },
      { label: t('workspace.delete'), onSelect: () => remove(row) },
    ]
  }

  return <>
    <div className="workspace-tree-tools">
      <TextInput type="search" aria-label={t('workspace.filter')} placeholder={t('workspace.filter')} value={filter} onChange={event => setFilter(event.target.value)} />
      <IconButton ref={createButton} className="workspace-touch" label={t('workspace.newFolder')} disabled={editorLocked} onClick={() => startCreate()}><Plus /></IconButton>
    </div>
    <div className="workspace-tree" role="tree" aria-label={t('workspace.directory')} ref={list}
      onPointerMove={event => {
        if (pointerInsideRef.current || !selected || menu || editing) return
        if (!canMovePointerFocus(event)) return
        pointerInsideRef.current = true
        if (list.current?.contains(document.activeElement)) return
        focus(selected.id, false, true)
      }}
      onPointerLeave={() => { pointerInsideRef.current = false }}>
      {rows.map((row, i) => {
        const editor = editing?.id === row.id ? editing : undefined
        const frozen = editor?.newFolder?.frozen
        function cancelEdit(form: HTMLFormElement | null) {
          finishEdit(form, !editor?.newFolder ? row.id : row.parentId ?? undefined)
        }
        const movable = !filter.trim() && !editor && row.kind !== 'thread'
        const rowExpanded = row.children.length ? rows[i + 1]?.parentId === row.id : undefined
        return <div key={row.id} className="workspace-row ui-list-row" role="treeitem" aria-level={row.level} data-ui-focus="row"
          tabIndex={selected === row ? 0 : -1} aria-selected={selected === row} aria-expanded={rowExpanded}
          aria-label={row.name} data-tree-row={row.id} data-tree-movable={movable || undefined} draggable={movable}
          data-tree-editing={editor ? '' : undefined}
          style={{ '--workspace-level': Math.min(6, row.level - 1) } as CSSProperties}
          onKeyDown={event => keys(event, row)} onFocus={event => {
            if (event.target !== event.currentTarget) return
            if (suppressUserFocusRef.current) {
              if (!selection) select(row.id, false)
              return
            }
            if (keyboardNavFocusRef.current) {
              keyboardNavFocusRef.current = false
              return
            }
            select(row.id, selection !== row.id)
          }}
          onClick={event => { if (!editor?.newFolder && !(event.target as Element).closest('button, input, form')) { focus(row.id, true); activate(row, event.currentTarget) } }}>
          <span className="workspace-row-chevron" aria-hidden="true">{row.children.length > 0 && <ChevronRight />}</span>
          <RowIcon row={row} />
          {editor ? <form ref={inlineForm} className="workspace-inline-name" onKeyDown={event => {
            if (event.key === 'Escape' && !event.nativeEvent.isComposing && event.keyCode !== 229) {
              event.preventDefault()
              event.stopPropagation()
              if (!editor.pending) cancelEdit(event.currentTarget)
            }
          }} onSubmit={event => {
            event.preventDefault()
            if (editor.pending) return
            const name = editor.value.trim()
            if (!name) { setEditing({ ...editor, error: t('controls.nameRequired') }); return }
            const form = event.currentTarget
            setEditing({ ...editor, pending: true })
            const request = editor.newFolder && (frozen ?? freezeTreeCreation(name, editor.newFolder.parentId, treeVersion))
            const saved = request ? createDirectory(request) : rename(row, name).then(() => row.id)
            void saved.then(id => {
              finishEdit(form, id)
            }).catch((error: Error) => {
              const uncertain = Boolean(request && !isCreateRejected(error))
              setEditing(current => current?.id === editor.id
                ? { ...current, pending: false, newFolder: current.newFolder && { ...current.newFolder, frozen: uncertain ? request : undefined },
                    error: uncertain ? t('workspace.createOutcomeUnknown') : error.message }
                : current)
            })
          }}>
            <TextInput autoFocus className="workspace-touch" value={editor.value}
              aria-label={editor.newFolder ? t('workspace.newFolder') : t('workspace.renameItem', { name: row.name })}
              invalid={Boolean(editor.error)} aria-describedby={editor.error ? `workspace-error-${row.id}` : undefined}
              readOnly={editor.pending || Boolean(frozen)} onFocus={event => event.currentTarget.select()}
              onChange={event => {
                if (editor.pending || frozen) return
                setEditing({ ...editor, value: event.target.value, error: undefined })
              }} />
            {editor.error && <span role="alert" className="workspace-field-error" id={`workspace-error-${row.id}`}>{editor.error}</span>}
            {editor.newFolder && <div className="workspace-inline-actions">
              <Button type="button" variant="secondary" size="compact" className="workspace-touch" onClick={event => cancelEdit(event.currentTarget.form)} disabled={editor.pending}>{t('shared.cancel')}</Button>
              <Button type="submit" size="compact" className="workspace-touch" loading={editor.pending}>{t(frozen ? 'workspace.retryCreation' : 'workspace.save')}</Button>
            </div>}
          </form> : <span className="ui-list-row-label" title={row.name}>{row.name}</span>}
          {!editor && row.kind !== 'session' && <div className="workspace-row-menu">
            <IconButton className="workspace-more workspace-touch" label={t('workspace.actions', { name: row.name })} size="compact"
              aria-haspopup="menu" aria-expanded={menu?.id === row.id} tabIndex={-1}
              onClick={event => setMenu(menu?.id === row.id ? undefined : { id: row.id, anchor: event.currentTarget })}><MoreHorizontal /></IconButton>
            {menu?.id === row.id && <Menu items={menuItems(row)} onClose={() => setMenu(undefined)} returnFocusTo={menu.anchor} />}
          </div>}
        </div>
      })}
      <div className="workspace-tree-root-drop" aria-hidden="true" data-tree-root-drop>{t('workspace.moveToRoot')}</div>
    </div>
  </>
}
