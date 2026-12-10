import { afterEach, expect, it, vi } from 'vitest'
import { offerWebRTC } from './webrtc'

const BUFFER_LIMIT = 256 * 1024
const RECORD_SIZE = 65_537

class FakeDataChannel extends EventTarget {
  binaryType: BinaryType = 'blob'
  bufferedAmount = 0
  bufferedAmountLowThreshold = 0
  readyState: RTCDataChannelState = 'open'
  readonly sent: number[] = []
  highWater = 0

  drainTo(amount: number): void {
    const wasAbove = this.bufferedAmount > this.bufferedAmountLowThreshold
    this.bufferedAmount = amount
    if (wasAbove && amount <= this.bufferedAmountLowThreshold) {
      this.dispatchEvent(new Event('bufferedamountlow'))
    }
  }

  send(record: Uint8Array): void {
    this.sent.push(record.byteLength)
    this.bufferedAmount += record.byteLength
    this.highWater = Math.max(this.highWater, this.bufferedAmount)
  }
}

class FakePeer extends EventTarget {
  connectionState: RTCPeerConnectionState = 'new'
  iceGatheringState: RTCIceGatheringState = 'complete'
  readonly sctp = { maxMessageSize: RECORD_SIZE }
  readonly localDescription: RTCSessionDescriptionInit = { type: 'offer', sdp: 'offer' }
  readonly channel = new FakeDataChannel()

  createDataChannel(): RTCDataChannel {
    return this.channel as unknown as RTCDataChannel
  }

  async createOffer(): Promise<RTCSessionDescriptionInit> {
    return this.localDescription
  }

  async setLocalDescription(): Promise<void> {}
  async setRemoteDescription(): Promise<void> {}
  close(): void {}
}

afterEach(() => vi.unstubAllGlobals())

it('submits synchronously and reserves room for one maximum-sized record', async () => {
  const peer = new FakePeer()
  vi.stubGlobal('RTCPeerConnection', class extends FakePeer {
    constructor() {
      super()
      return peer
    }
  })
  const carrier = await offerWebRTC([], async () => 'answer', new AbortController().signal)
  const channel = peer.channel
  const record = new Uint8Array(RECORD_SIZE)
  new DataView(record.buffer).setUint16(0, RECORD_SIZE - 2)

  carrier.send(record)
  carrier.send(record)
  const drain = carrier.send(record)

  expect(channel.sent).toHaveLength(3)
  expect(channel.bufferedAmount).toBe(3 * RECORD_SIZE)
  expect(drain).toBeInstanceOf(Promise)
  let drained = false
  void (drain as Promise<void>).then(() => { drained = true })
  await Promise.resolve()
  expect(drained).toBe(false)

  channel.drainTo(BUFFER_LIMIT - RECORD_SIZE + 1)
  await Promise.resolve()
  expect(drained).toBe(false)
  channel.drainTo(BUFFER_LIMIT - RECORD_SIZE)
  await drain
  const nextDrain = carrier.send(record) as Promise<void>

  expect(channel.sent).toHaveLength(4)
  expect(channel.highWater).toBe(BUFFER_LIMIT)

  carrier.close()
  await expect(nextDrain).rejects.toBeDefined()
})
