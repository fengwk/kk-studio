import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { ThreadMergePanel } from './ThreadMergePanel'

const target = { id: '11', title: 'Main', cwd: '/main', headEntryId: '101', canCompare: true }
const source = { id: '22', title: 'Topic', cwd: '/topic', headEntryId: '202', canCompare: true }
const denied = { ...source, id: '33', canCompare: false }
const props = {
  targetThreadId: target.id, targetTitle: target.title, targetHeadEntryId: target.headEntryId,
  workspaceMode: 'MANAGED' as const, canMerge: true, threads: [target, denied, source], onPrefill: vi.fn(),
}

describe('ThreadMergePanel', () => {
  it.each([
    { canMerge: false }, { workspaceMode: 'EXISTING' as const }, { threads: [target, denied] },
    { threads: [{ ...target, canCompare: false }, source] }, { threads: [target, { ...source, headEntryId: '' }] },
    { targetHeadEntryId: '102' },
  ])('hides ineligible merges: %j', overrides => {
    render(<ThreadMergePanel {...props} {...overrides} />)
    expect(screen.queryByRole('button')).toBeNull()
  })

  it('does not substitute a different source when permissions change during editing', () => {
    const onPrefill = vi.fn()
    const { rerender } = render(<ThreadMergePanel {...props} onPrefill={onPrefill} />)
    fireEvent.click(screen.getByRole('button'))
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Only docs' } })
    rerender(<ThreadMergePanel {...props} threads={[target, { ...denied, canCompare: true }]} onPrefill={onPrefill} />)
    expect(screen.getByRole('button', { name: /加入目标草稿|Add to target draft/ })).toBeDisabled()
    rerender(<ThreadMergePanel {...props} canMerge={false} onPrefill={onPrefill} />)
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(onPrefill).not.toHaveBeenCalled()
  })

  it('prefills only an eligible fixed source and the actual target ID', () => {
    render(<ThreadMergePanel {...props} />)
    fireEvent.click(screen.getByRole('button'))
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Only docs' } })
    fireEvent.click(screen.getByRole('button', { name: /加入目标草稿|Add to target draft/ }))
    expect(props.onPrefill).toHaveBeenCalledOnce()
    const prompt = props.onPrefill.mock.calls[0][0]
    expect(prompt).toContain('built-in kk-cli Skill')
    expect(prompt).toContain('kk-cli thread workspace compare 22 --head 202')
    expect(prompt).toContain('Target Thread ID: 11')
    expect(prompt).toContain('Target history head: 101')
    expect(prompt).toContain('Only docs')
    expect(prompt).toContain('Do not delete or modify the source Branch')
  })
})
