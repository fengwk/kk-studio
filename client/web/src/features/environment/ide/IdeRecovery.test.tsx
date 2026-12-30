import { fireEvent, render, screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import { IdeRecovery } from './IdeRecovery'

const send = vi.hoisted(() => vi.fn())
vi.mock('@/shared/api/client', () => ({ request: send }))

const entry = {
  key: '11111111-1111-4111-8111-111111111111.json', version: '22222222-2222-4222-8222-222222222222',
  documents: 1, complete: false, createdAt: '2026-01-01',
}

it('assembles split UTF-8 in an isolated buffer and deletes only the confirmed version', async () => {
  send.mockResolvedValueOnce({ entries: [entry], cursor: '' })
    .mockResolvedValueOnce({ path: '/draft', content: '5A==', more: true })
    .mockResolvedValueOnce({ path: '/draft', content: 'uK0=', more: false })
    .mockResolvedValueOnce({})
  const { rerender } = render(<IdeRecovery environmentId="12" ready />)
  fireEvent.click(screen.getByRole('button', { name: '恢复备份' }))
  expect(send.mock.calls[0][1].body).not.toHaveProperty('chatSpaceId')
  fireEvent.click(await screen.findByText('文档 1'))
  const buffer = await screen.findByRole('textbox')
  expect(buffer).toHaveValue('中')
  expect(send.mock.calls[2][1].body).toMatchObject({ offset: 1, version: entry.version, delete: false })
  fireEvent.change(buffer, { target: { value: 'new' } })
  const create = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test')
  const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
  fireEvent.click(screen.getByText('导出副本'))
  expect(click).toHaveBeenCalledOnce()
  expect(await (create.mock.calls[0][0] as Blob).text()).toBe('new')
  fireEvent.click(screen.getByText('清理备份'))
  expect(send).toHaveBeenCalledTimes(3)
  fireEvent.click(screen.getByText('确认永久删除'))
  expect(await screen.findByText('暂无备份')).toBeVisible()
  rerender(<IdeRecovery environmentId="12" ready={false} />)
  expect(screen.getByRole('textbox')).toHaveValue('new')
  expect(send.mock.calls[3][1].body).toMatchObject({ key: entry.key, version: entry.version, delete: true })
})

it('reads a full 256 KiB chunk and its UTF-8 tail using only the environment and backup version', async () => {
  const chunk = 'a'.repeat(256 * 1024)
  send.mockResolvedValueOnce({ entries: [entry], cursor: '' })
    .mockResolvedValueOnce({ path: '/large', content: btoa(chunk), more: true })
    .mockResolvedValueOnce({ path: '/large', content: '5bC+', more: false })
  render(<IdeRecovery environmentId="12" ready />)
  fireEvent.click(screen.getByRole('button', { name: '恢复备份' }))
  fireEvent.click(await screen.findByText('文档 1'))
  expect(await screen.findByRole('textbox')).toHaveValue(`${chunk}尾`)
  expect(send).toHaveBeenLastCalledWith('POST /api/ide/environments/{environmentId}/recovery', {
    path: { environmentId: '12' },
    body: { cursor: '', key: entry.key, version: entry.version, document: 0, offset: chunk.length, delete: false },
  })
})

it('keeps a changed backup visible and requires fresh confirmation after failed cleanup', async () => {
  send.mockResolvedValueOnce({ entries: [entry], cursor: '' }).mockRejectedValueOnce(new Error('stale version'))
  render(<IdeRecovery environmentId="12" ready />)
  fireEvent.click(screen.getByRole('button', { name: '恢复备份' }))
  fireEvent.click(await screen.findByText('清理备份'))
  fireEvent.click(screen.getByText('确认永久删除'))
  expect(await screen.findByRole('alert')).toBeVisible()
  expect(screen.getByText('清理备份')).toBeEnabled()
  expect(screen.queryByText('确认永久删除')).not.toBeInTheDocument()
})
