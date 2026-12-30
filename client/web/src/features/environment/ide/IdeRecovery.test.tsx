import { fireEvent, render, screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import { IdeRecovery } from './IdeRecovery'

const send = vi.hoisted(() => vi.fn())
vi.mock('@/shared/api/client', () => ({ request: send }))

it('assembles split UTF-8 in an isolated buffer and deletes only the confirmed version', async () => {
  const entry = { key: 'backup.json', version: 'v1', documents: 1, complete: false, createdAt: '2026-01-01' }
  send.mockResolvedValueOnce({ entries: [entry], cursor: '' })
    .mockResolvedValueOnce({ path: '/draft', content: '5A==', more: true })
    .mockResolvedValueOnce({ path: '/draft', content: 'uK0=', more: false })
    .mockResolvedValueOnce({})
  const { rerender } = render(<IdeRecovery environmentId="12" spaceId="34" ready />)
  fireEvent.click(screen.getByRole('button', { name: '恢复备份' }))
  fireEvent.click(await screen.findByText('文档 1'))
  const buffer = await screen.findByRole('textbox')
  expect(buffer).toHaveValue('中')
  expect(send.mock.calls[2][1].body).toMatchObject({ chatSpaceId: '34', offset: 1, version: 'v1', delete: false })
  fireEvent.change(buffer, { target: { value: 'new' } })
  fireEvent.click(screen.getByText('清理备份'))
  expect(send).toHaveBeenCalledTimes(3)
  fireEvent.click(screen.getByText('确认永久删除'))
  expect(await screen.findByText('暂无备份')).toBeVisible()
  rerender(<IdeRecovery environmentId="12" spaceId="34" ready={false} />)
  expect(screen.getByRole('textbox')).toHaveValue('new')
  expect(send.mock.calls[3][1].body).toMatchObject({ key: entry.key, version: 'v1', delete: true })
})
