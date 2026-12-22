import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { setLocale } from '@/shared/i18n'
import { ApprovalArgumentsSection } from './ToolCallPreviewSections'

describe('shell 审批执行方式', () => {
  it.each([
    ['zh-CN', '后台运行', '时限（秒）'],
    ['en-US', 'Background execution', 'Time limit (seconds)'],
  ] as const)('%s 显示后台运行和秒数单位', (locale, background, timeout) => {
    setLocale(locale)
    const { container } = render(<ApprovalArgumentsSection toolName="shell" argumentsJson={JSON.stringify({
      timeout_seconds: 1800, background: true, command: 'npm test', workdir: '/repo',
    })} />)
    expect(screen.getByText(background)).toBeInTheDocument()
    expect(screen.getByText(timeout)).toBeInTheDocument()
    expect(screen.getByText('1800')).toBeInTheDocument()
    expect(Array.from(container.querySelectorAll('dt'), (node) => node.textContent))
      .toEqual(['command', 'workdir', background, timeout])
  })

  it('不补造未提供的后台标记或时限', () => {
    render(<ApprovalArgumentsSection toolName="shell" argumentsJson='{"command":"pwd"}' />)
    expect(screen.queryByText('后台运行')).not.toBeInTheDocument()
    expect(screen.queryByText('时限（秒）')).not.toBeInTheDocument()
  })

  it('无效 JSON 明示不可读，不呈现参数', () => {
    const { container } = render(<ApprovalArgumentsSection argumentsJson='{' />)
    expect(container.querySelector('.thread-tool-approval-unreadable')).not.toBeNull()
    expect(container.querySelector('dl')).toBeNull()
  })

  it.each(['null', '[]', '{}'])('没有参数对象时不显示空卡片：%s', (argumentsJson) => {
    const { container } = render(<ApprovalArgumentsSection argumentsJson={argumentsJson} />)
    expect(container).toBeEmptyDOMElement()
  })

  it('长参数折叠预览保留完整正文', () => {
    const value = 'x'.repeat(400)
    const { container } = render(<ApprovalArgumentsSection argumentsJson={JSON.stringify({ input: value })} />)
    expect(container.querySelector('summary')?.textContent).toBe(`${value.slice(0, 160)}…`)
    expect(container.querySelector('details pre')?.textContent).toBe(value)
  })

  it('其他工具保留原始参数名', () => {
    render(<ApprovalArgumentsSection toolName="custom" argumentsJson='{"background":false,"timeout_seconds":1}' />)
    expect(screen.getByText('background')).toBeInTheDocument()
    expect(screen.getByText('timeout_seconds')).toBeInTheDocument()
    expect(screen.getByText('false')).toBeInTheDocument()
  })
})
