import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { getCanvas, listCanvasFunctions } from '@/features/canvas/canvas-api'
import { CanvasWorkbench } from '@/features/canvas/CanvasWorkbench'
import { ApiError } from '@/shared/api/client'
import type { CanvasSnapshotDTO } from '@/shared/api/generated/contracts'
import { createMockIDBFactory } from '@/test-support/mock-idb'

const CANVAS_ID = '8d3b8a2e-4b9f-4c5d-9e6f-1a2b3c4d5e6f'
const REFRESH_FAILED = '未能加载最新画布，当前显示上次读取的内容。'

const { subscriptions } = vi.hoisted(() => ({ subscriptions: new Set<{ onResync?: () => void }>() }))
vi.mock('@/platform/app-events', () => ({
  useApplicationEvents: () => ({
    subscribe: (_resource: unknown, listener: { onResync?: () => void }) => {
      subscriptions.add(listener)
      return () => subscriptions.delete(listener)
    },
  }),
}))
vi.mock('@/features/canvas/canvas-api', async importOriginal => ({
  ...await importOriginal<typeof import('@/features/canvas/canvas-api')>(),
  getCanvas: vi.fn(),
  listCanvasFunctions: vi.fn(),
}))
/** 舞台依赖 React Flow；这里只需要一个能看出是否被卸载的输入框。 */
vi.mock('@/features/canvas/CanvasStage', () => ({ CanvasStage: () => <input aria-label="正在编辑" /> }))

const canvas: CanvasSnapshotDTO = {
  document: { id: CANVAS_ID, title: 'Board', revision: '1', createdAt: 1786291200000, updatedAt: 1786291200000 },
  nodes: [],
  groups: [],
  references: [],
}

beforeEach(() => {
  subscriptions.clear()
  vi.stubGlobal('indexedDB', createMockIDBFactory())
  vi.mocked(listCanvasFunctions).mockResolvedValue([])
  vi.mocked(getCanvas).mockReset().mockResolvedValue(canvas)
})

/** 打开画布并在舞台里留下未提交的输入。 */
async function openAndType() {
  const user = userEvent.setup()
  render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
    <CanvasWorkbench canvasId={CANVAS_ID} viewSlot={0} userId="user-1" />
  </QueryClientProvider>)
  await user.type(await screen.findByLabelText('正在编辑'), 'half a sentence')
  return user
}

function resync() {
  act(() => subscriptions.forEach(listener => listener.onResync?.()))
}

describe('CanvasWorkbench refresh', () => {
  it('keeps the open editor and offers retry when rereading the canvas fails temporarily', async () => {
    const user = await openAndType()
    vi.mocked(getCanvas).mockRejectedValueOnce(new ApiError('offline', undefined, 'network_error'))
    resync()

    expect(await screen.findByText(REFRESH_FAILED)).toBeVisible()
    expect(screen.getByLabelText('正在编辑')).toHaveValue('half a sentence')

    await user.click(screen.getByRole('button', { name: '重试' }))
    await vi.waitFor(() => expect(screen.queryByText(REFRESH_FAILED)).not.toBeInTheDocument())
    expect(screen.getByLabelText('正在编辑')).toHaveValue('half a sentence')
  })

  it('stops showing the canvas once the server no longer finds it for this user', async () => {
    await openAndType()
    vi.mocked(getCanvas).mockRejectedValueOnce(new ApiError('missing', 404))
    resync()

    expect(await screen.findByText('画布不存在')).toBeVisible()
    expect(screen.queryByLabelText('正在编辑')).not.toBeInTheDocument()
    expect(screen.queryByText(REFRESH_FAILED)).not.toBeInTheDocument()
  })
})
