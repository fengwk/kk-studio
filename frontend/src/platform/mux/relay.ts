import { x25519 } from '@noble/curves/ed25519.js'
import { ErrorCode } from './frame'
import { MuxError, MuxSession } from './session'
import type { MuxStream } from './session'
import { offerWebRTC } from './webrtc'

const encoder = new TextEncoder()
const browserStaticPrivateKey = crypto.getRandomValues(new Uint8Array(32))
const browserStaticPublicKey = x25519.getPublicKey(browserStaticPrivateKey)

/** This tab's stable Noise public key, encoded as canonical unpadded Base64URL. */
export const relayPublicKey = encodeBase64Url(browserStaticPublicKey)

export interface IssuedRelay {
  ticket: string
  ticketRef: string
  target: {
    environmentId: string
    instanceId: string
    generation: string
    /** Canonical unpadded Base64URL encoding of the target's raw 32-byte X25519 key. */
    publicKey: string
  }
}

function encodeBase64Url(bytes: Uint8Array): string {
  let binary = ''
  for (const byte of bytes) binary += String.fromCharCode(byte)
  return btoa(binary).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '')
}

function decodeBase64Url(value: string, name: string): Uint8Array {
  if (!/^[A-Za-z0-9_-]{43}$/.test(value)) throw new TypeError(`Invalid ${name} encoding`)
  const standard = value.replaceAll('-', '+').replaceAll('_', '/')
  const padded = standard.padEnd(Math.ceil(standard.length / 4) * 4, '=')
  let binary: string
  try {
    binary = atob(padded)
  } catch {
    throw new TypeError(`Invalid ${name} encoding`)
  }
  const bytes = Uint8Array.from(binary, character => character.charCodeAt(0))
  if (encodeBase64Url(bytes) !== value) throw new TypeError(`Non-canonical ${name} encoding`)
  return bytes
}

function requireText(value: string, name: string): void {
  if (!value || value.trim() !== value) throw new TypeError(`Invalid ${name}`)
}

export interface OpenedRelay {
  session: MuxSession
  route: 'p2p' | 'relay'
}

export class RelayTargetRelocated extends Error {}

/** Retry only an explicit Studio refusal before carrier acceptance, never inner AUTH or OPEN. */
export async function openWithRelayRelocation<T>(open: () => Promise<T>): Promise<T> {
  try {
    return await open()
  } catch (error) {
    if (!(error instanceof RelayTargetRelocated)) throw error
    return open()
  }
}

/** Opens a FILE-scoped relay ticket and returns its authenticated inner Noise session. */
export async function openRelay(
  outer: MuxSession,
  issued: IssuedRelay,
  exchangeRtc?: (ref: string, offer: string, signal: AbortSignal) => Promise<string>,
): Promise<OpenedRelay> {
  requireText(issued.ticketRef, 'relay ticket reference')
  requireText(issued.target.environmentId, 'target environment ID')
  const auth = decodeBase64Url(issued.ticket, 'relay ticket')
  const remoteStaticPublicKey = decodeBase64Url(issued.target.publicKey, 'target public key')
  if (auth.length !== 32) throw new TypeError('Relay ticket must be 32 bytes')
  if (remoteStaticPublicKey.length !== 32) throw new TypeError('Target public key must be 32 bytes')

  const params = encoder.encode(JSON.stringify({
    ticketRef: issued.ticketRef,
    targetEnvironmentId: issued.target.environmentId,
    ...(exchangeRtc && typeof RTCPeerConnection !== 'undefined' ? { rtc: true } : {}),
  }))
  const relay = outer.openStream('relay', params, 1)
  const openTimeout = setTimeout(() => relay.reset(), 15_000)
  let acknowledgement: Uint8Array
  try {
    acknowledgement = await relay.accepted
  } catch (error) {
    relay.reset()
    if (error instanceof MuxError && error.code === ErrorCode.REFUSED_STREAM && error.message === 'TARGET_RELOCATED') {
      throw new RelayTargetRelocated('Relay target relocated before OPEN_ACK')
    }
    throw error
  } finally {
    clearTimeout(openTimeout)
  }

  const options = {
    profile: 'noise', initiator: true, staticPrivateKey: browserStaticPrivateKey, remoteStaticPublicKey, auth,
  } as const
  let direct: Awaited<ReturnType<typeof offerWebRTC>> | undefined
  if (acknowledgement.length) {
    try {
      const setup = JSON.parse(new TextDecoder().decode(acknowledgement)) as { stunUrls?: unknown }
      if (!exchangeRtc || !Array.isArray(setup.stunUrls) || setup.stunUrls.length > 16 ||
          setup.stunUrls.some(url => typeof url !== 'string')) throw new Error('Invalid RTC setup')
      try {
        direct = await offerWebRTC(setup.stunUrls, (offer, signal) => exchangeRtc(issued.ticketRef, offer, signal),
          AbortSignal.timeout(5_000))
      } catch {
        // No inner session or AUTH has started; use the already authorized relay.
      }
      await relay.write(Uint8Array.of(direct ? 1 : 0))
    } catch (error) {
      direct?.close()
      relay.reset()
      throw error
    }
  }
  let inner: MuxSession
  try {
    inner = direct?.connect(options) ?? new MuxSession({
      send: bytes => relay.write(bytes),
      close: () => relay.reset(),
    }, options)
  } catch (error) {
    direct?.close()
    relay.reset()
    throw error
  }
  if (direct) {
    void inner.closed.then(() => relay.reset())
    // A direct-session lease stays idle. Any input or closure ends it.
    void relay[Symbol.asyncIterator]().next().then(() => inner.close(), () => inner.close())
  } else {
    void pumpRelay(relay, inner)
  }
  try {
    await inner.ready
    return { session: inner, route: direct ? 'p2p' : 'relay' }
  } catch (error) {
    inner.close()
    throw error
  }
}

async function pumpRelay(relay: MuxStream, inner: MuxSession): Promise<void> {
  try {
    for await (const bytes of relay) inner.receive(bytes)
    inner.close()
  } catch {
    inner.close()
  }
}
