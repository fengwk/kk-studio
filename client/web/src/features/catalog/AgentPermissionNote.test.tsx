import { render, screen } from '@testing-library/react'
import { expect, it } from 'vitest'
import { AgentPermissionNote } from './AgentPermissionNote'
import { agentPermissionMode } from './agent-permissions'

it('shows only known permission facts and marks bypass as warning', () => {
  const { container, rerender } = render(<AgentPermissionNote args={[]} />)
  expect(container).toBeEmptyDOMElement()
  for (const [probed, text] of [['bypass', '直接执行，不询问'], ['approval', '执行前询问，开启 YOLO 后直接执行'], ['prompts_denied', '需要确认的操作会被拒绝'], ['native', '沿用本机设置']]) {
    rerender(<AgentPermissionNote args={[]} probed={probed} />)
    expect(screen.getByText(text)).toBeInTheDocument()
    expect(screen.getByText(text).classList.contains('is-warning')).toBe(probed === 'bypass')
  }
  rerender(<AgentPermissionNote args={['--permission-mode', 'plan']} probed="bypass" />)
  expect(screen.getByText('plan')).toBeInTheDocument()
})
it('uses explicit arguments before probe defaults', () => {
  expect(agentPermissionMode(['--dangerously-skip-permissions'], 'native')).toBe('bypass')
  expect(agentPermissionMode(['--permission-mode=plan'], 'bypass')).toBe('plan')
  expect(agentPermissionMode(['--settings', '/config'], 'bypass')).toBe('native')
  expect(agentPermissionMode(['--permission-mode'])).toBeNull()
  expect(agentPermissionMode(['--permission-mode='])).toBeNull()
  expect(agentPermissionMode(['other'])).toBeNull()
})

it('recognizes every bridge explicit override form', () => {
  for (const flag of ['permission-prompts', 'allow-dangerously-skip-permissions', 'settings']) {
    for (const args of [[`--${flag}`, 'value'], [`--${flag}=value`]]) expect(agentPermissionMode(args, 'bypass')).toBe('native')
  }
  expect(agentPermissionMode(['--dangerously-skip-permissions=value'], 'bypass')).toBe('native')
})
