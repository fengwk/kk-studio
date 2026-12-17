import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'
import { ApiError } from '@/shared/api/client'
import { setLocale } from '@/shared/i18n'
import { TreeCreationDialog } from './TreeCreationDialog'
import type { TreeCreation } from './chat-space-action-retry'

beforeEach(() => setLocale('en-US'))

const conflict = new ApiError('Tree version changed', 409, 'version_conflict')

it.each([
  ['direct response', conflict],
  ['translated response', new Error('The space changed', { cause: conflict })],
] as const)('retries the frozen request until a %s confirms rejection', async (_, rejection) => {
  const user = userEvent.setup()
  const create = vi.fn<(request: TreeCreation<string | null>) => Promise<void>>()
    .mockRejectedValueOnce(new Error('Connection lost'))
    .mockRejectedValueOnce(rejection)
    .mockResolvedValue(undefined)
  const cancel = vi.fn()
  const { rerender } = render(<TreeCreationDialog kind="canvas" folderId={null} treeVersion="1" onCreate={create} onCancel={cancel} />)
  const name = screen.getByRole('textbox', { name: 'Name' })
  await user.type(name, ' Plan ')
  await user.click(screen.getByRole('button', { name: 'Create canvas' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('No confirmation received')
  expect(name).toHaveAttribute('readonly')
  expect(screen.getByRole('button', { name: 'Cancel' })).toBeEnabled()

  // A directory update between attempts must not change a possibly accepted request.
  rerender(<TreeCreationDialog kind="canvas" folderId="other" treeVersion="2" onCreate={create} onCancel={cancel} />)
  await user.click(screen.getByRole('button', { name: 'Retry creation' }))
  const original = create.mock.calls[0][0]
  expect(original).toEqual({ name: 'Plan', folderId: null, expectedTreeVersion: '1', key: expect.any(String) })
  expect(create.mock.calls[1][0]).toEqual(original)
  expect(await screen.findByRole('alert')).toHaveTextContent(rejection.message)
  expect(name).not.toHaveAttribute('readonly')

  await user.clear(name)
  await user.type(name, 'Revised')
  await user.click(screen.getByRole('button', { name: 'Create canvas' }))
  const replacement = create.mock.calls[2][0]
  expect(replacement).toEqual({ name: 'Revised', folderId: 'other', expectedTreeVersion: '2', key: expect.any(String) })
  expect(replacement.key).not.toBe(original.key)
})

it('allows cancelling an unconfirmed creation without sending it again', async () => {
  const user = userEvent.setup()
  const create = vi.fn().mockRejectedValue(new Error('Connection lost'))
  const cancel = vi.fn()
  render(<TreeCreationDialog kind="canvas" folderId={null} treeVersion="1" onCreate={create} onCancel={cancel} />)
  await user.type(screen.getByRole('textbox', { name: 'Name' }), 'Plan')
  await user.click(screen.getByRole('button', { name: 'Create canvas' }))
  await screen.findByRole('button', { name: 'Retry creation' })
  await user.click(screen.getByRole('button', { name: 'Cancel' }))
  expect(cancel).toHaveBeenCalledOnce()
  expect(create).toHaveBeenCalledOnce()
})

// Folders use the same naming dialog as Canvas, titled and confirmed as a folder.
it('names a folder in its target folder', async () => {
  const user = userEvent.setup()
  const create = vi.fn<(request: TreeCreation<string | null>) => Promise<void>>().mockResolvedValue(undefined)
  render(<TreeCreationDialog kind="folder" folderId="parent" treeVersion="3" onCreate={create} onCancel={vi.fn()} />)
  expect(screen.getByRole('dialog', { name: 'New folder' })).toBeInTheDocument()
  await user.type(screen.getByRole('textbox', { name: 'Name' }), 'Plans')
  await user.click(screen.getByRole('button', { name: 'Create folder' }))
  expect(create).toHaveBeenCalledWith({ name: 'Plans', folderId: 'parent', expectedTreeVersion: '3', key: expect.any(String) })
})
