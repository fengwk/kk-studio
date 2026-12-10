import { fireEvent, render, screen } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { ChatSpaceTree } from './ChatSpaceTree'

const createSession = vi.fn()
const createFolder = vi.fn()

function renderEmptyTree() {
  return render(<ChatSpaceTree
    roots={[]}
    index={new Map()}
    expanded={new Set()}
    toggle={vi.fn()}
    open={vi.fn()}
    createCanvas={vi.fn()}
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
})
