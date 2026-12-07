import { fireEvent, render, screen } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { ChatSpaceTree } from './ChatSpaceTree'

const createSession = vi.fn()

function renderEmptyTree() {
  return render(<ChatSpaceTree
    roots={[]}
    index={new Map()}
    expanded={new Set()}
    toggle={vi.fn()}
    open={vi.fn()}
    createCanvas={vi.fn()}
    createSession={createSession}
    treeVersion="1"
    createDirectory={vi.fn(async () => 'created')}
    rename={vi.fn(async () => {})}
    remove={vi.fn()}
    move={vi.fn()}
  />)
}

describe('ChatSpaceTree', () => {
  beforeEach(() => {
    setLocale('en-US')
    createSession.mockClear()
  })

  it('shows an empty state outside the tree and starts session creation from either action', () => {
    renderEmptyTree()

    const emptyMessage = screen.getByText('There are no sessions in this space yet')
    expect(emptyMessage.closest('[role="tree"]')).toBeNull()
    expect(screen.getByRole('tree')).toBeInTheDocument()

    const createButtons = screen.getAllByRole('button', { name: 'New session' })
    expect(createButtons).toHaveLength(2)
    fireEvent.click(createButtons[0]!)
    expect(createSession).toHaveBeenCalledOnce()

    fireEvent.click(createButtons[1]!)
    expect(createSession).toHaveBeenCalledTimes(2)
  })
})
