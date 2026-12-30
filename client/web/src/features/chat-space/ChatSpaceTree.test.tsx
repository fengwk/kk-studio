import { fireEvent, render, screen } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import type { TreeRow } from './resource-tree'
import { ChatSpaceTree } from './ChatSpaceTree'

const createSession = vi.fn()
const createFolder = vi.fn()

function renderEmptyTree() {
  return render(<ChatSpaceTree writable
    roots={[]}
    index={new Map()}
    expanded={new Set()}
    toggle={vi.fn()}
    open={vi.fn()}
    createFolder={createFolder}
    createSession={createSession}
    rename={vi.fn(async () => {})}
    remove={vi.fn()}
    move={vi.fn()}
  />)
}

describe('ChatSpaceTree', () => {
  beforeEach(() => {
    setLocale('en-US')
    createSession.mockClear()
    createFolder.mockClear()
  })

  it('keeps search visible in an empty directory and creates root items from the plus menu', () => {
    renderEmptyTree()

    const emptyMessage = screen.getByText('Empty directory')
    expect(emptyMessage.closest('[role="tree"]')).toBeNull()
    expect(screen.getByRole('tree')).toBeInTheDocument()

    const search = screen.getByRole('searchbox', { name: 'Search directory' })
    const add = screen.getByRole('button', { name: 'New item' })
    expect(add).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByRole('menu')).toBeNull()
    fireEvent.click(add)
    const session = screen.getByRole('menuitem', { name: 'New session' })
    expect(session).toHaveFocus()
    fireEvent.click(session)
    expect(createSession).toHaveBeenCalledOnce()
    expect(screen.queryByRole('menu')).toBeNull()

    fireEvent.change(search, { target: { value: 'missing' } })
    expect(screen.getByText('No matching items')).toBeVisible()
    fireEvent.click(add)
    fireEvent.click(screen.getByRole('menuitem', { name: 'New folder' }))
    expect(search).toHaveValue('')
    expect(createFolder).toHaveBeenCalledExactlyOnceWith(null)
    expect(screen.queryByRole('menu')).toBeNull()
  })

  // 意图：目录项重命名统一通过回调触发外层弹窗（菜单 / F2 / r），不渲染行内输入框；分支行忽略重命名热键。
  it('delegates rename to callback via menu, F2, and r without rendering inline inputs', () => {
    const rename = vi.fn()
    const threadRow: TreeRow = { id: 't-1', kind: 'thread', name: 'main', parentId: 's-1', level: 2, children: [] }
    const sessionRow: TreeRow = { id: 's-1', kind: 'session', name: 'Planning', parentId: null, level: 1, children: [threadRow] }
    const index = new Map<string, TreeRow>([[sessionRow.id, sessionRow], [threadRow.id, threadRow]])
    render(<ChatSpaceTree writable
      roots={[sessionRow]}
      index={index}
      expanded={new Set([sessionRow.id])}
      toggle={vi.fn()}
      open={vi.fn()}
      createFolder={vi.fn()}
      createSession={vi.fn()}
      rename={rename}
      remove={vi.fn()}
      move={vi.fn()}
    />)

    const sessionItem = screen.getByRole('treeitem', { name: 'Planning' })
    fireEvent.keyDown(sessionItem, { key: 'F2' })
    fireEvent.keyDown(sessionItem, { key: 'r' })
    fireEvent.click(screen.getByRole('button', { name: 'Actions for Planning' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Rename' }))
    expect(rename).toHaveBeenCalledTimes(3)
    expect(rename).toHaveBeenNthCalledWith(1, sessionRow)
    expect(rename).toHaveBeenNthCalledWith(2, sessionRow)
    expect(rename).toHaveBeenNthCalledWith(3, sessionRow)
    expect(screen.queryByRole('textbox')).toBeNull()

    const threadItem = screen.getByRole('treeitem', { name: 'main' })
    fireEvent.keyDown(threadItem, { key: 'F2' })
    fireEvent.keyDown(threadItem, { key: 'r' })
    expect(rename).toHaveBeenCalledTimes(5)
    expect(rename).toHaveBeenLastCalledWith(sessionRow.children[0])
  })

  it('keeps a drag alive across a tree refresh and ends it when writes are disabled', () => {
    const tree = (name: string, writable = true) => {
      const row: TreeRow = { id: 'folder', kind: 'folder', name, parentId: null, level: 1, children: [] }
      return <ChatSpaceTree writable={writable} roots={[row]} index={new Map([[row.id, row]])}
        expanded={new Set()} toggle={vi.fn()} open={vi.fn()} createFolder={vi.fn()} createSession={vi.fn()}
        rename={vi.fn()} remove={vi.fn()} move={vi.fn()} />
    }
    const view = render(tree('Before'))
    fireEvent.dragStart(screen.getByRole('treeitem', { name: 'Before' }), { dataTransfer: { setData: vi.fn() } })
    expect(screen.getByRole('tree')).toHaveAttribute('data-tree-dragging')
    view.rerender(tree('After'))
    expect(screen.getByRole('treeitem', { name: 'After' })).toHaveAttribute('data-tree-dragging')
    view.rerender(tree('After', false))
    expect(screen.getByRole('tree')).not.toHaveAttribute('data-tree-dragging')
  })

  it('never deletes sessions and hides branch deletion from non-owners', () => {
    const sessionRow: TreeRow = { id: 's1', kind: 'session', name: 'Planning', parentId: null, level: 1,
      children: [{ id: 't1', kind: 'thread', name: 'main', parentId: 's1', level: 2, children: [] }] }
    const remove = vi.fn()
    render(<ChatSpaceTree writable roots={[sessionRow]} index={new Map([[sessionRow.id, sessionRow]])}
      expanded={new Set([sessionRow.id])} toggle={vi.fn()} open={vi.fn()} createFolder={vi.fn()} createSession={vi.fn()}
      rename={vi.fn()} remove={remove} move={vi.fn()} />)

    const row = screen.getByRole('treeitem', { name: 'Planning' })
    fireEvent.keyDown(row, { key: 'Delete' })
    expect(remove).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: 'Actions for Planning' }))
    expect(screen.queryByRole('menuitem', { name: 'Delete' })).toBeNull()
    fireEvent.keyDown(screen.getByRole('treeitem', { name: 'main' }), { key: 'Delete' })
    expect(remove).not.toHaveBeenCalled()
  })
})
