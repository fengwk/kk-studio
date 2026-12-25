import { x25519 } from '@noble/curves/ed25519.js'
import { MuxSession, type MuxStream } from './session'

const staticPrivateKey = crypto.getRandomValues(new Uint8Array(32))

function encodeKey(bytes: Uint8Array): string {
  return btoa(String.fromCharCode(...bytes)).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '')
}

/** One X25519 identity for this page load. */
export const relayPublicKey = encodeKey(x25519.getPublicKey(staticPrivateKey))

export function tabPublicKey(): string {
  return relayPublicKey
}

export function daemonNoiseOptions(publicKey: string) {
  if (!/^[A-Za-z0-9_-]{43}$/.test(publicKey)) throw new TypeError('Invalid Daemon key')
  const bytes = atob(publicKey.replaceAll('-', '+').replaceAll('_', '/') + '=')
  const remoteStaticPublicKey = Uint8Array.from(bytes, character => character.charCodeAt(0))
  if (encodeKey(remoteStaticPublicKey) !== publicKey) throw new TypeError('Invalid Daemon key')
  return { profile: 'noise', initiator: true, staticPrivateKey, remoteStaticPublicKey, auth: new Uint8Array() } as const
}

export function relaySession(relay: MuxStream, options: ReturnType<typeof daemonNoiseOptions>): MuxSession {
  const session = new MuxSession({
    send: bytes => relay.write(bytes),
    end: () => { void relay.closeWrite().catch(() => {}) },
    close: () => relay.reset(),
  }, options)
  void (async () => {
    try {
      for await (const bytes of relay) session.receive(bytes)
      // The Daemon has drained. Answer with FIN before the session resets what is left.
      await relay.closeWrite()
    } finally {
      session.close()
    }
  })().catch(() => {})
  return session
}
