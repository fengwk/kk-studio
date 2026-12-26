import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { MetaMessageBlock } from '@/features/thread/runtime/thread-panel/messages/MetaMessageBlock'
import { EntryCutContext } from '@/features/thread/runtime/thread-panel/entry-branch-context'
import type { MetaDialogueMessage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { setLocale } from '@/shared/i18n'

describe('MetaMessageBlock', () => {
  // 意图：回合 footer 的 hover 明细必须由真实 turnUsage 事实生成完整数字与全称字段，
  // 而不是复述可见的紧凑缩写，也不带任何缩略图例。
  it('builds the hover readout from the turn usage facts instead of a compact legend', () => {
    const usageText = '↑203 · ↓51 · R4.1k · $0.003 · cache 95% · 87 tok/s'
    const message: MetaDialogueMessage = {
      id: 'meta-msg-1',
      role: 'meta',
      kind: 'turn_usage',
      subjectEntryId: null,
      text: usageText,
      turnUsage: {
        input: 203,
        output: 51,
        cacheRead: 4_100,
        cacheWrite: 0,
        reasoning: 12,
        providerTotal: 4_366,
        cost: { currency: 'USD', amount: '0.003' },
      },
      createdAt: 1000,
    }

    render(<MetaMessageBlock message={message} />)

    const block = screen.getByText(usageText)
    expect(block).toBeInTheDocument()
    expect(block).toHaveClass('thread-meta-text')

    const title = block.getAttribute('title') ?? ''
    // 完整数字 + 全称字段：无缓存输入含推理，费用如实引用读取投影。
    expect(title).toContain('输入 token: 203')
    expect(title).toContain('输出 token: 51')
    expect(title).toContain('推理 token: 12')
    expect(title).toContain('缓存读取: 4100')
    expect(title).toContain('USD 0.003')
    // 紧凑缩写图例不参与 hover 读数。
    expect(title).not.toContain('↑')
    expect(title).toContain('目录价计算')
  })

  // 意图：没有 usage 事实的回合 footer 不得伪造读数，hover 明细整段省略。
  it('omits the hover readout when the turn carries no usage facts', () => {
    const message: MetaDialogueMessage = {
      id: 'meta-msg-nousage',
      role: 'meta',
      kind: 'turn_usage',
      subjectEntryId: null,
      text: '',
      endEntryId: 'end-nousage',
      createdAt: 1000,
    }

    render(<MetaMessageBlock message={message} />)

    const block = document.querySelector('.thread-meta-text')
    expect(block).toBeEmptyDOMElement()
    expect(block).not.toHaveAttribute('title')
    expect(document.querySelector('.thread-block-meta'))
      .toHaveAttribute('data-turn-end', 'end-nousage')
  })

  // The fork action is offered only for a real turn end when the current root supports session forks.
  it('requests a fork using the turn end entry id', () => {
    const requestFork = vi.fn()
    const requestBranch = vi.fn()
    const message: MetaDialogueMessage = {
      id: 'meta-msg-fork', role: 'meta', kind: 'turn_usage', subjectEntryId: null, text: '',
      endEntryId: 'turn-end-id', createdAt: 1000,
    }

    render(<EntryCutContext.Provider value={{ fork: requestFork, branch: requestBranch }}><MetaMessageBlock message={message} /></EntryCutContext.Provider>)
    fireEvent.click(screen.getByRole('button', { name: '从此处新建会话' }))
    expect(requestFork).toHaveBeenCalledWith('turn-end-id')
    fireEvent.click(screen.getByRole('button', { name: '从此处分支' }))
    expect(requestBranch).toHaveBeenCalledWith('turn-end-id')
  })

  it('omits the usage readout when turn usage is absent in both locales', () => {
    const message: MetaDialogueMessage = {
      id: 'meta-msg-locale',
      role: 'meta',
      kind: 'turn_usage',
      subjectEntryId: null,
      text: '',
      endEntryId: 'end-locale',
      createdAt: 1000,
    }

    setLocale('en-US')
    const first = render(<MetaMessageBlock message={message} />)
    expect(first.container.querySelector('.thread-meta-text')?.textContent).toBe('')
    first.unmount()

    setLocale('zh-CN')
    const second = render(<MetaMessageBlock message={message} />)
    expect(second.container.querySelector('.thread-meta-text')?.textContent).toBe('')
  })
})
