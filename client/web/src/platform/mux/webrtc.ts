import { MAX_RECORD_BODY_SIZE, RECORD_HEADER_SIZE } from './frame'
import { MuxSession } from './session'
import type { MuxSessionOptions, MuxTransport } from './session'

const LABEL = 'kk-studio-mux'
const BUFFERED_AMOUNT = 256 * 1024

type NoiseInitiator = Extract<MuxSessionOptions, { profile: 'noise'; initiator: true }>

class WebRTCCarrier implements MuxTransport {
  readonly maxRecordSize: number
  private readonly lifetime = new AbortController()

  constructor(private readonly peer: RTCPeerConnection, private readonly channel: RTCDataChannel) {
    this.maxRecordSize = Math.min(peer.sctp!.maxMessageSize, MAX_RECORD_BODY_SIZE + RECORD_HEADER_SIZE)
    // Reserve a whole record before the session selects its next frame.
    channel.bufferedAmountLowThreshold = BUFFERED_AMOUNT - this.maxRecordSize
    channel.addEventListener('close', () => this.close())
    channel.addEventListener('error', () => this.close())
    peer.addEventListener('connectionstatechange', () => {
      if (peer.connectionState === 'failed' || peer.connectionState === 'closed') this.close()
    })
  }

  /** Starts the ordinary inner Noise session only after carrier selection. */
  connect(options: NoiseInitiator): MuxSession {
    this.lifetime.signal.throwIfAborted()
    let session: MuxSession
    try {
      session = new MuxSession(this, options)
    } catch (error) {
      this.close()
      throw error
    }
    this.lifetime.signal.addEventListener('abort', () => session.close(), { once: true })
    this.channel.addEventListener('message', ({ data }: MessageEvent<unknown>) => {
      if (data instanceof ArrayBuffer && data.byteLength <= MAX_RECORD_BODY_SIZE + RECORD_HEADER_SIZE) {
        session.receive(new Uint8Array(data))
      } else {
        session.close()
      }
    }, { signal: this.lifetime.signal })
    return session
  }

  send(record: Uint8Array<ArrayBufferLike>): void | Promise<void> {
    this.lifetime.signal.throwIfAborted()
    if (record.byteLength <= RECORD_HEADER_SIZE || record.byteLength > this.maxRecordSize ||
        new DataView(record.buffer, record.byteOffset, RECORD_HEADER_SIZE).getUint16(0) + RECORD_HEADER_SIZE !== record.byteLength) {
      throw new RangeError('Invalid WebRTC record size')
    }
    if (this.channel.bufferedAmount + this.maxRecordSize > BUFFERED_AMOUNT) {
      throw new Error('WebRTC send buffer capacity was not reserved')
    }
    this.channel.send(record.slice())
    if (this.channel.bufferedAmount + this.maxRecordSize > BUFFERED_AMOUNT) {
      return until(this.channel, 'bufferedamountlow', this.lifetime.signal,
        () => this.channel.bufferedAmount + this.maxRecordSize <= BUFFERED_AMOUNT)
    }
  }

  /** Sends the buffered records first, unlike closing the peer. The close event then ends the connection. */
  end(): void {
    this.channel.close()
  }

  close(): void {
    if (this.lifetime.signal.aborted) return
    this.lifetime.abort()
    this.peer.close()
  }
}

function until(target: EventTarget, event: string, signal: AbortSignal, ready: () => boolean): Promise<void> {
  return new Promise((resolve, reject) => {
    signal.throwIfAborted()
    if (ready()) return resolve()
    const cleanup = () => {
      target.removeEventListener(event, onEvent)
      signal.removeEventListener('abort', onAbort)
    }
    const onEvent = () => {
      if (!ready()) return
      cleanup()
      resolve()
    }
    const onAbort = () => {
      cleanup()
      reject(signal.reason)
    }
    target.addEventListener(event, onEvent)
    signal.addEventListener('abort', onAbort)
  })
}

// Leave most of the setup budget for signaling, ICE connectivity and Noise.
const ICE_GATHERING_WINDOW_MS = 1_000

function gatherOffer(peer: RTCPeerConnection, signal: AbortSignal): Promise<string> {
  return new Promise((resolve, reject) => {
    signal.throwIfAborted()
    const cleanup = () => {
      clearTimeout(timer)
      peer.removeEventListener('icegatheringstatechange', check)
      signal.removeEventListener('abort', abort)
    }
    const finish = (complete: boolean) => {
      const sdp = peer.localDescription?.sdp
      if (sdp && /^a=candidate:/m.test(sdp)) {
        cleanup()
        resolve(sdp)
      } else if (complete) {
        cleanup()
        reject(new Error('WebRTC gathered no ICE candidates'))
      }
    }
    const check = () => {
      if (peer.iceGatheringState === 'complete') finish(true)
    }
    const abort = () => {
      cleanup()
      reject(signal.reason)
    }
    const timer = setTimeout(() => finish(peer.iceGatheringState === 'complete'), ICE_GATHERING_WINDOW_MS)
    peer.addEventListener('icegatheringstatechange', check)
    signal.addEventListener('abort', abort, { once: true })
    check()
  })
}

/** Sends one offer with the ICE candidates available after bounded gathering. */
export async function offerWebRTC(
  stunUrls: readonly string[],
  exchange: (offer: string, signal: AbortSignal) => Promise<string>,
  signal: AbortSignal,
): Promise<WebRTCCarrier> {
  signal.throwIfAborted()
  if (typeof RTCPeerConnection === 'undefined') throw new Error('WebRTC unavailable')
  const peer = new RTCPeerConnection({ iceServers: stunUrls.length ? [{ urls: [...stunUrls] }] : [] })
  const setupFailure = new AbortController()
  const setup = AbortSignal.any([signal, setupFailure.signal])
  const stop = () => peer.close()
  const fail = () => setupFailure.abort(new Error('WebRTC setup failed'))
  setup.addEventListener('abort', stop, { once: true })
  try {
    const channel = peer.createDataChannel(LABEL, { ordered: true })
    channel.binaryType = 'arraybuffer'
    channel.addEventListener('close', fail, { signal: setupFailure.signal })
    channel.addEventListener('error', fail, { signal: setupFailure.signal })
    peer.addEventListener('connectionstatechange', () => {
      if (peer.connectionState === 'failed') fail()
    }, { signal: setupFailure.signal })
    await peer.setLocalDescription(await peer.createOffer())
    const offer = await gatherOffer(peer, setup)
    const answer = await exchange(offer, setup)
    setup.throwIfAborted()
    await peer.setRemoteDescription({ type: 'answer', sdp: answer })
    await until(channel, 'open', setup, () => channel.readyState === 'open')
    if (!peer.sctp || !(peer.sctp.maxMessageSize >= 98)) throw new Error('WebRTC message limit too small')
    return new WebRTCCarrier(peer, channel)
  } catch (error) {
    peer.close()
    throw error
  } finally {
    setup.removeEventListener('abort', stop)
    setupFailure.abort()
  }
}
