import { act, render, waitFor } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { ApplicationEventProvider } from '@/platform/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { useResourceSync } from '../useResourceSync'

const TREE = { kind: 'thread-tree', id: '286424977992236885' } as const

function ResourceSyncHarness({ resource = TREE, options }: {
  resource?: Parameters<typeof useResourceSync>[0]
  options: Parameters<typeof useResourceSync>[1]
}) {
  useResourceSync(resource, options)
  return null
}

describe('useResourceSync', () => {
  it('keeps subscribed sync by default and consumes rejected async sync promises', async () => {
    const rejected = new Error('read failed')
    const sync = vi.fn().mockRejectedValue(rejected)
    const onSyncError = vi.fn()
    const sockets = new FakeApplicationEventChannelHarness()
    const view = render(
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        <ResourceSyncHarness options={{ sync, onSyncError }} />
      </ApplicationEventProvider>,
    )
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource: TREE }]))

    act(() => socket.emitServer({ type: 'subscribed', resource: TREE, cursor: 'a'.repeat(64) }))
    await waitFor(() => expect(onSyncError).toHaveBeenCalledWith(rejected))
    expect(sync).toHaveBeenCalledTimes(1)

    view.unmount()
  })

  it('can skip sync on subscribed and handle resource errors without automatic retries', async () => {
    const sync = vi.fn()
    const onError = vi.fn()
    const sockets = new FakeApplicationEventChannelHarness()
    const view = render(
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        <ResourceSyncHarness options={{ sync, syncOnSubscribed: false, onError }} />
      </ApplicationEventProvider>,
    )
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource: TREE }]))

    act(() => socket.emitServer({ type: 'subscribed', resource: TREE, cursor: 'a'.repeat(64) }))
    act(() => socket.emitServer({
      type: 'error',
      resource: TREE,
      code: 'TREE_SNAPSHOT_FAILED',
      message: 'snapshot failed',
    }))

    expect(sync).not.toHaveBeenCalled()
    expect(onError).toHaveBeenCalledWith('TREE_SNAPSHOT_FAILED', 'snapshot failed')
    view.unmount()
  })

  it.each([true, false])('handles resync exactly once (custom handler: %s)', async custom => {
    const sync = vi.fn()
    const resource = { kind: 'thread', id: TREE.id } as const
    const onResync = vi.fn()
    const sockets = new FakeApplicationEventChannelHarness()
    render(
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        <ResourceSyncHarness resource={resource} options={{ sync, syncOnSubscribed: false, onResync: custom ? onResync : undefined }} />
      </ApplicationEventProvider>,
    )
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource }]))
    act(() => socket.emitServer({ type: 'subscribed', resource, cursor: '0' }))
    expect(sync).not.toHaveBeenCalled()
    expect(onResync).not.toHaveBeenCalled()
    act(() => socket.emitServer({ type: 'resync', resource }))
    expect(onResync).toHaveBeenCalledTimes(custom ? 1 : 0)
    expect(sync).toHaveBeenCalledTimes(custom ? 0 : 1)
  })

  it('forwards snapshot-ref to the caller hook', async () => {
    const sync = vi.fn()
    const onSnapshotRef = vi.fn()
    const sockets = new FakeApplicationEventChannelHarness()
    const view = render(
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        <ResourceSyncHarness options={{ sync, syncOnSubscribed: false, onSnapshotRef }} />
      </ApplicationEventProvider>,
    )
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource: TREE }]))

    // 完整消息原样转发（执行树不带 version）。
    act(() => socket.emitServer({ type: 'snapshot-ref', resource: TREE }))
    expect(onSnapshotRef).toHaveBeenCalledWith({ type: 'snapshot-ref', resource: TREE })
    expect(sync).not.toHaveBeenCalled()

    view.unmount()
  })

  it('falls back to an authoritative sync when the caller has no snapshot-ref handler', async () => {
    const sync = vi.fn()
    const sockets = new FakeApplicationEventChannelHarness()
    const view = render(
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        <ResourceSyncHarness options={{ sync, syncOnSubscribed: false }} />
      </ApplicationEventProvider>,
    )
    const socket = sockets.openLatest()
    await waitFor(() => expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource: TREE }]))

    act(() => socket.emitServer({ type: 'snapshot-ref', resource: TREE }))
    expect(sync).toHaveBeenCalledTimes(1)

    view.unmount()
  })
})
