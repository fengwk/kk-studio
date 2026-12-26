import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline-builder'
import { UserMessageBlock } from '@/features/thread/runtime/thread-panel/messages/UserMessageBlock'

import { TempAttachmentContext } from './TempAttachmentChip'
import type { ApplicationEventManager } from '@/platform/app-events/manager'
import { TempFileError } from '@/platform/mux/tempFile'
import * as tempFileApi from '@/platform/mux/tempFile'
import { daemonConnections, RegrantRequiredError } from '@/platform/mux/daemon-connections'
import type { MuxStream } from '@/platform/mux/session'

const text = (value: string) => ({ type: 'text' as const, text: value })
const tempFile = (name: string, receiptId: string) => ({
  type: 'temp_file' as const,
  receiptId,
  name,
  relativePath: `.kk-studio/temp/a/${name}`,
})
const RECEIPT_A = '77777777-7777-4777-8777-777777777771'
const RECEIPT_B = '77777777-7777-4777-8777-777777777772'

function message(contents: Record<string, unknown>[]) {
  const timeline = buildThreadTimeline([{
    entryId: 'user-1',
    sessionId: 'session-1',
    parentEntryId: null,
    entryType: 'MESSAGE',
    payload: { message: { role: 'USER', contents } },
    createdAt: 1790380800,
    usageCost: null,
  }], [], [])
  const projected = timeline.messages[0]!
  if (projected.role !== 'user') {
    throw new Error('Expected a user message')
  }
  return projected
}

describe('UserMessageBlock ordered contents', () => {
  // 从持久消息投影到实际 DOM，确保不是只在组件 mock 中保留顺序。
  it.each([
    [text('这是啥'), tempFile('a.png', RECEIPT_A), text('老鼠么')],
    [tempFile('a.png', RECEIPT_A), text('中间'), tempFile('b.png', RECEIPT_B)],
    [text('前'), tempFile('a.png', RECEIPT_A), tempFile('b.png', RECEIPT_B), text('后')],
    [tempFile('a.png', RECEIPT_A)],
    [text('第一行\n第二行'), text('另一段')],
  ])('preserves content order for %j', (...contents) => {
    const projected = message(contents)
    const events = { requestFileGrant: vi.fn(), maintainFileGrant: vi.fn() } as unknown as ApplicationEventManager
    const { container, unmount } = render(
      <TempAttachmentContext.Provider value={{
        chatSpaceId: 'space',
        events,
        archive: vi.fn(),
        readArchive: async () => null,
      }}>
        <UserMessageBlock message={projected} />
      </TempAttachmentContext.Provider>,
    )
    const section = container.querySelector('.thread-block-user')!
    const actual = [...section.children].map((child) => {
      const download = child.querySelector('button.resource-attachment-download')
      return download ? { type: 'temp_file', name: download.textContent } : { type: 'text', text: child.textContent }
    })
    expect(actual).toEqual(contents.map((content) =>
      content.type === 'temp_file'
        ? { type: 'temp_file', name: content.name }
        : { type: 'text', text: content.text },
    ))
    unmount()
  })

  // 附件上下文不可用时，错误占位也必须保留在原位置。
  it('keeps an unavailable temp attachment between text blocks', () => {
    const { container } = render(
      <UserMessageBlock message={message([text('前'), tempFile('gone.png', RECEIPT_A), text('后')])} />,
    )
    expect(screen.getByText('资源不可用')).toBeInTheDocument()
    const blocks = container.querySelector('.thread-block-user')!.children
    expect(blocks[0]).toHaveTextContent('前')
    expect(blocks[1]).toHaveTextContent('gone.png')
    expect(blocks[1]).toHaveTextContent('资源不可用')
    expect(blocks[2]).toHaveTextContent('后')
  })

  it('reads the historical attachment by receipt and marks expired bytes unavailable', async () => {
    const receiptId = '77777777-7777-4777-8777-777777777777'
    const requestFileGrant = vi.fn().mockRejectedValue(new TempFileError('EXPIRED'))
    const events = { requestFileGrant, maintainFileGrant: vi.fn() } as unknown as ApplicationEventManager
    render(<TempAttachmentContext.Provider value={{ chatSpaceId: 'space', events, archive: vi.fn(), readArchive: async () => null }}>
      <UserMessageBlock message={message([{ type: 'temp_file', receiptId, name: 'draft.png', relativePath: '.kk-studio/temp/a/draft.png' }])} />
    </TempAttachmentContext.Provider>)
    const download = screen.getByRole('button', { name: /draft\.png/ })
    fireEvent.click(download)
    await waitFor(() => expect(requestFileGrant).toHaveBeenCalledWith(expect.objectContaining({
      mode: 'read', receiptId, chatSpaceId: 'space', operationId: expect.any(String),
    }), expect.any(AbortSignal)))
    expect(await screen.findByText('资源不可用')).toBeInTheDocument()
    expect(download).toBeDisabled()
    expect(screen.queryByRole('img')).not.toBeInTheDocument()
  })

  it('re-grants once when reading a receipt needs a new Daemon connection', async () => {
    const receiptId = '77777777-7777-4777-8777-777777777777'
    const target = {
      environmentId: '11111111-1111-4111-8111-111111111111',
      daemonInstanceId: '22222222-2222-4222-8222-222222222222', daemonPublicKey: 'A'.repeat(43), p2p: null,
    }
    const requestFileGrant = vi.fn().mockResolvedValue(target)
    const stop = vi.fn()
    const events = {
      requestFileGrant, maintainFileGrant: vi.fn().mockResolvedValue(stop),
    } as unknown as ApplicationEventManager
    const openStream = vi.spyOn(daemonConnections, 'openStream')
      .mockRejectedValueOnce(new RegrantRequiredError('Daemon instance changed'))
      .mockResolvedValueOnce({ stream: {} as MuxStream, route: 'Relay' })
    const operationIds: string[] = []
    const read = vi.spyOn(tempFileApi, 'readTempFile').mockImplementation(async (connection, operationId, _write, signal) => {
      operationIds.push(operationId)
      await connection.openStream('file', new Uint8Array(), 2, signal)
      return 'Relay'
    })
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    try {
      render(<TempAttachmentContext.Provider value={{ chatSpaceId: 'space', events, archive: vi.fn(), readArchive: async () => null }}>
        <UserMessageBlock message={message([{ type: 'temp_file', receiptId, name: 'draft.txt', relativePath: '.kk-studio/temp/a/draft.txt' }])} />
      </TempAttachmentContext.Provider>)
      fireEvent.click(screen.getByRole('button', { name: /draft\.txt/ }))
      await waitFor(() => expect(click).toHaveBeenCalledOnce())
      expect(requestFileGrant).toHaveBeenCalledTimes(2)
      const firstIntent = requestFileGrant.mock.calls[0]![0]
      expect(requestFileGrant.mock.calls[1]![0]).toEqual(firstIntent)
      expect(firstIntent).toMatchObject({ mode: 'read', receiptId, operationId: expect.any(String) })
      expect(operationIds).toEqual([firstIntent.operationId, firstIntent.operationId])
      expect(openStream).toHaveBeenCalledTimes(2)
      expect(stop).toHaveBeenCalledTimes(2)
    } finally {
      click.mockRestore()
      read.mockRestore()
      openStream.mockRestore()
    }
  })

  it('downloads archived history through the Session and never opens a host relay', async () => {
    const receiptId = '77777777-7777-4777-8777-777777777777'
    const requestFileGrant = vi.fn()
    const events = { requestFileGrant, maintainFileGrant: vi.fn() } as unknown as ApplicationEventManager
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    const readArchive = vi.fn().mockResolvedValue(new Blob(['saved']))
    try {
      render(<TempAttachmentContext.Provider value={{ chatSpaceId: 'space', events, archive: vi.fn(), readArchive }}>
        <UserMessageBlock message={message([{ type: 'temp_file', receiptId, name: 'saved.txt', relativePath: '.kk-studio/temp/a/saved.txt' }])} />
      </TempAttachmentContext.Provider>)
      fireEvent.click(screen.getByRole('button', { name: /saved\.txt/ }))
      await waitFor(() => expect(click).toHaveBeenCalledOnce())
      expect(readArchive).toHaveBeenCalledWith(receiptId, expect.any(AbortSignal))
      expect(requestFileGrant).not.toHaveBeenCalled()
    } finally {
      click.mockRestore()
    }
  })

  // 无资源的纯文本展示模型无需构造内容数组，空文本不制造空块。
  it('renders plain text and omits empty text blocks', () => {
    const base = message([text('纯文本')])
    const { container, rerender } = render(<UserMessageBlock message={{ ...base, contents: undefined }} />)
    expect(screen.getByText('纯文本')).toBeInTheDocument()
    rerender(<UserMessageBlock message={{ ...base, contents: [text('')] }} />)
    expect(container.querySelector('.thread-block-user')).toBeEmptyDOMElement()
  })
})
