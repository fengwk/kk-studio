import { afterEach, describe, expect, it, vi } from 'vitest'
import { fromBinary, create, toBinary } from '@bufbuild/protobuf'
import { EndToEndOpenSchema } from '@/shared/api/generated/control_pb'
import { FileOpenSchema, FileReplySchema } from '@/shared/api/generated/file_pb'
import { FileGrantError, type ApplicationEventManager } from '@/platform/app-events/manager'
import { daemonConnections, RegrantRequiredError, TargetChangedError } from '@/platform/mux/daemon-connections'
import type { MuxStream } from '@/platform/mux/session'
import { bindTempAttachmentUpload } from './temp-attachments'

const target = {
  environmentId: '11111111-1111-4111-8111-111111111111',
  daemonInstanceId: '22222222-2222-4222-8222-222222222222',
  daemonPublicKey: 'A'.repeat(43),
  p2p: null,
}
const operationId = '33333333-3333-4333-8333-333333333333'
const receiptId = '44444444-4444-4444-8444-444444444444'

function delimited(bytes: Uint8Array): Uint8Array {
  const result = new Uint8Array(bytes.length + 4)
  new DataView(result.buffer).setUint32(0, bytes.length)
  result.set(bytes, 4)
  return result
}

function testStream(): MuxStream {
  const ack = toBinary(FileReplySchema, create(FileReplySchema, { status: 'RESULT' }))
  const final = delimited(toBinary(FileReplySchema, create(FileReplySchema, { status: 'COMPLETE', receiptId })))
  return {
    id: 1, type: 'file', priority: 2, accepted: Promise.resolve(ack),
    write: vi.fn(async () => {}), closeWrite: vi.fn(async () => {}), reset: vi.fn(),
    async *[Symbol.asyncIterator]() { yield final },
  }
}

afterEach(() => vi.restoreAllMocks())

describe('temp attachment file grants', () => {
  it('starts maintenance after grant acquisition and releases it after a routed upload', async () => {
    const stop = vi.fn()
    const stream = testStream()
    const openStream = vi.spyOn(daemonConnections, 'openStream').mockResolvedValue({ stream, route: 'P2P' })
    const intent = {
      mode: 'upload' as const, chatSpaceId: '55555555-5555-4555-8555-555555555555',
      environmentId: target.environmentId, cwd: '/workspace', sessionId: '66666666-6666-4666-8666-666666666666',
      threadId: '77777777-7777-4777-8777-777777777777',
    }
    const events = {
      requestFileGrant: vi.fn().mockResolvedValue(target),
      maintainFileGrant: vi.fn().mockResolvedValue(stop),
    } as unknown as ApplicationEventManager
    const upload = bindTempAttachmentUpload(events, intent)
    const route = vi.fn()

    await expect(upload(operationId, new File(['data'], 'data.txt'), vi.fn(), new AbortController().signal, false, route))
      .resolves.toEqual({ receiptId, route: 'P2P' })

    expect(events.requestFileGrant).toHaveBeenCalledWith({ ...intent, operationId }, expect.any(AbortSignal))
    expect(events.maintainFileGrant).toHaveBeenCalledWith({ ...intent, operationId }, expect.any(AbortSignal))
    expect(openStream).toHaveBeenCalledOnce()
    const opened = fromBinary(EndToEndOpenSchema, openStream.mock.calls[0]![2])
    expect(opened.reference).toBe(operationId)
    expect(fromBinary(FileOpenSchema, opened.params).mode).toBe('upload')
    expect(route).toHaveBeenCalledOnce()
    expect(route).toHaveBeenCalledWith('P2P')
    expect(stop).toHaveBeenCalledOnce()
  })

  it('re-grants once with the same operation ID after a connection requires a regrant', async () => {
    const stop = vi.fn()
    const events = {
      requestFileGrant: vi.fn().mockResolvedValue(target),
      maintainFileGrant: vi.fn().mockResolvedValue(stop),
    } as unknown as ApplicationEventManager
    const openStream = vi.spyOn(daemonConnections, 'openStream')
      .mockRejectedValueOnce(new RegrantRequiredError('Daemon instance changed'))
      .mockResolvedValueOnce({ stream: testStream(), route: 'Relay' })
    const intent = {
      chatSpaceId: '55555555-5555-4555-8555-555555555555',
      environmentId: target.environmentId, cwd: '/workspace', sessionId: '66666666-6666-4666-8666-666666666666',
      threadId: '77777777-7777-4777-8777-777777777777',
    }
    const upload = bindTempAttachmentUpload(events, intent)

    await expect(upload(operationId, new File(['data'], 'data.txt'), vi.fn(), new AbortController().signal, false))
      .resolves.toEqual({ receiptId, route: 'Relay' })

    expect(events.requestFileGrant).toHaveBeenCalledTimes(2)
    expect(events.requestFileGrant).toHaveBeenNthCalledWith(1, { ...intent, mode: 'upload', operationId }, expect.any(AbortSignal))
    expect(events.requestFileGrant).toHaveBeenNthCalledWith(2, { ...intent, mode: 'upload', operationId }, expect.any(AbortSignal))
    expect(events.maintainFileGrant).toHaveBeenCalledTimes(2)
    expect(openStream).toHaveBeenCalledTimes(2)
    expect(fromBinary(EndToEndOpenSchema, openStream.mock.calls[1]![2]).reference).toBe(operationId)
    expect(stop).toHaveBeenCalledTimes(2)
  })

  it('does not re-grant or retry an upload after the daemon target changes', async () => {
    const stop = vi.fn()
    const events = {
      requestFileGrant: vi.fn().mockResolvedValue(target),
      maintainFileGrant: vi.fn().mockResolvedValue(stop),
    } as unknown as ApplicationEventManager
    const targetChanged = new TargetChangedError('Daemon instance changed')
    const openStream = vi.spyOn(daemonConnections, 'openStream').mockRejectedValue(targetChanged)
    const upload = bindTempAttachmentUpload(events, {
      chatSpaceId: '55555555-5555-4555-8555-555555555555',
      environmentId: target.environmentId, cwd: '/workspace', sessionId: '66666666-6666-4666-8666-666666666666',
      threadId: '77777777-7777-4777-8777-777777777777',
    })

    await expect(upload(operationId, new File(['data'], 'data.txt'), vi.fn(), new AbortController().signal, false))
      .rejects.toBe(targetChanged)

    expect(events.requestFileGrant).toHaveBeenCalledOnce()
    expect(events.maintainFileGrant).toHaveBeenCalledOnce()
    expect(openStream).toHaveBeenCalledOnce()
    expect(stop).toHaveBeenCalledOnce()
  })

  it('does not re-grant an upload after its signal is aborted', async () => {
    const controller = new AbortController()
    const stop = vi.fn()
    const events = {
      requestFileGrant: vi.fn().mockResolvedValue(target),
      maintainFileGrant: vi.fn().mockResolvedValue(stop),
    } as unknown as ApplicationEventManager
    const openStream = vi.spyOn(daemonConnections, 'openStream').mockImplementationOnce(async () => {
      controller.abort()
      throw new RegrantRequiredError('Daemon instance changed')
    })
    const upload = bindTempAttachmentUpload(events, {
      chatSpaceId: '55555555-5555-4555-8555-555555555555',
      environmentId: target.environmentId, cwd: '/workspace', sessionId: '66666666-6666-4666-8666-666666666666',
      threadId: '77777777-7777-4777-8777-777777777777',
    })

    await expect(upload(operationId, new File(['data'], 'data.txt'), vi.fn(), controller.signal, false))
      .rejects.toMatchObject({ name: 'AbortError' })

    expect(events.requestFileGrant).toHaveBeenCalledOnce()
    expect(events.maintainFileGrant).toHaveBeenCalledOnce()
    expect(openStream).toHaveBeenCalledOnce()
    expect(stop).toHaveBeenCalledOnce()
  })

  it('does not mask a grant failure as an upload success', async () => {
    const events = {
      requestFileGrant: vi.fn().mockRejectedValue(new FileGrantError('OFFLINE')),
      maintainFileGrant: vi.fn(),
    } as unknown as ApplicationEventManager
    const upload = bindTempAttachmentUpload(events, {
      chatSpaceId: '55555555-5555-4555-8555-555555555555',
      environmentId: target.environmentId, cwd: '/workspace', sessionId: '66666666-6666-4666-8666-666666666666',
      threadId: '77777777-7777-4777-8777-777777777777',
    })
    await expect(upload(operationId, new File(['data'], 'data.txt'), vi.fn(), new AbortController().signal, false))
      .rejects.toMatchObject({ status: 'OFFLINE' })
  })
})
