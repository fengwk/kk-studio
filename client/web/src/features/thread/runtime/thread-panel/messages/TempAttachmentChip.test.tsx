import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { ApplicationEventManager } from '@/platform/app-events/manager'
import * as tempFileApi from '@/platform/mux/tempFile'
import { TempFileError } from '@/platform/mux/tempFile'
import { ArchivedSpaceContext } from '../../archived-space-context'
import { TempAttachmentChip, TempAttachmentContext } from './TempAttachmentChip'

const RECEIPT_ID = '77777777-7777-4777-8777-777777777777'

function renderChip(overrides: { archived?: boolean; readArchive?: () => Promise<Blob | null> } = {}) {
  const target = {
    environmentId: '11111111-1111-4111-8111-111111111111',
    daemonInstanceId: '22222222-2222-4222-8222-222222222222',
    daemonPublicKey: 'A'.repeat(43),
    p2p: null,
  }
  const events = {
    requestFileGrant: vi.fn().mockResolvedValue(target),
    maintainFileGrant: vi.fn().mockReturnValue(vi.fn()),
  } as unknown as ApplicationEventManager
  render(
    <TempAttachmentContext.Provider value={{
      chatSpaceId: 'space-1',
      events,
      archive: vi.fn(),
      readArchive: vi.fn(overrides.readArchive ?? (() => Promise.resolve(null))),
    }}>
      <ArchivedSpaceContext.Provider value={overrides.archived ?? false}>
        <TempAttachmentChip name="draft.txt" receiptId={RECEIPT_ID} />
      </ArchivedSpaceContext.Provider>
    </TempAttachmentContext.Provider>,
  )
}

describe('TempAttachmentChip', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it.each([true, false])('allows download but not save in archived spaces (saved: %s)', async saved => {
    const read = vi.spyOn(tempFileApi, 'readTempFile').mockResolvedValue('Relay')
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    renderChip({ archived: true, readArchive: async () => saved ? new Blob(['content']) : null })
    expect(screen.getAllByRole('button')).toHaveLength(1)
    fireEvent.click(screen.getByRole('button', { name: '下载 draft.txt' }))
    await waitFor(() => expect(click).toHaveBeenCalledOnce())
    expect(read).toHaveBeenCalledTimes(saved ? 0 : 1)
  })

  it('downloads through the relay without secure-context randomUUID', async () => {
    vi.stubGlobal('crypto', { getRandomValues: crypto.getRandomValues.bind(crypto) })
    const read = vi.spyOn(tempFileApi, 'readTempFile').mockResolvedValue('Relay')
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    renderChip()
    fireEvent.click(screen.getByRole('button', { name: '下载 draft.txt' }))
    await waitFor(() => expect(click).toHaveBeenCalledOnce())
    expect(read).toHaveBeenCalledOnce()
  })

  it('shows a failure for digest mismatch and allows retrying the download', async () => {
    const read = vi.spyOn(tempFileApi, 'readTempFile')
      .mockRejectedValueOnce(new TempFileError('DIGEST_MISMATCH'))
      .mockResolvedValueOnce('Relay')
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    renderChip()
    const download = screen.getByRole('button', { name: '下载 draft.txt' })
    fireEvent.click(download)

    expect(await screen.findByText('资源不可用')).toBeInTheDocument()
    expect(download).not.toBeDisabled()

    fireEvent.click(download)
    await waitFor(() => expect(read).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(screen.queryByText('资源不可用')).not.toBeInTheDocument())
    expect(download).not.toBeDisabled()
    expect(click).toHaveBeenCalledTimes(1)
  })

  it('shows offline hint without disabling the download button', async () => {
    const read = vi.spyOn(tempFileApi, 'readTempFile').mockRejectedValue(new TempFileError('OFFLINE'))

    renderChip()
    const download = screen.getByRole('button', { name: '下载 draft.txt' })
    fireEvent.click(download)

    expect(await screen.findByText('离线')).toBeInTheDocument()
    expect(screen.queryByText('资源不可用')).not.toBeInTheDocument()
    expect(download).not.toBeDisabled()
    expect(read).toHaveBeenCalledTimes(1)
  })
})
