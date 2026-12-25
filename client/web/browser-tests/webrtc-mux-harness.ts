import { x25519 } from '@noble/curves/ed25519.js'
import { offerWebRTC } from '../src/platform/mux/webrtc'

const fromBase64 = (value: string) => Uint8Array.from(atob(value), c => c.charCodeAt(0))

declare global {
  interface Window {
    exchangeWebRTC: (offer: { SDP: string; Source: string }) => Promise<string>
    runWebRTCProbe: typeof runWebRTCProbe
  }
}

async function runWebRTCProbe(credentials: { Target: string; Secret: string }) {
  const staticPrivateKey = crypto.getRandomValues(new Uint8Array(32))
  const source = btoa(String.fromCharCode(...x25519.getPublicKey(staticPrivateKey)))
  const carrier = await offerWebRTC([], SDP => window.exchangeWebRTC({ SDP, Source: source }), AbortSignal.timeout(10_000))
  const session = carrier.connect({
    profile: 'noise', initiator: true, staticPrivateKey,
    remoteStaticPublicKey: fromBase64(credentials.Target), auth: fromBase64(credentials.Secret),
  })
  try {
    await session.ready
    const stream = session.openStream('file', undefined, 2)
    await stream.accepted
    const payload = Uint8Array.from({ length: 65_536 }, (_, i) => i % 251)
    await stream.write(payload)
    let count = 0
    for await (const chunk of stream) {
      if (!chunk.every((byte, index) => byte === payload[count + index])) throw new Error('Incorrect echo bytes')
      count += chunk.length
    }
    // The Daemon has finished, so the drained session closes with these records still buffered.
    session.goAway()
    await stream.write(new Uint8Array(200 * 1024))
    await stream.closeWrite()
    await session.closed
    return { count, limit: carrier.maxRecordSize }
  } finally {
    session.close()
  }
}

window.runWebRTCProbe = runWebRTCProbe
