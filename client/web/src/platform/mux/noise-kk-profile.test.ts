import { readFileSync } from 'node:fs'
import { x25519 } from '@noble/curves/ed25519.js'
import { describe, expect, it } from 'vitest'
import { NoiseHandshake } from './noise'

interface NoiseProfileVector {
  protocol_name: string
  prologue: string
  initiator_static_private: string
  initiator_static_public: string
  initiator_ephemeral_private: string
  responder_static_private: string
  responder_static_public: string
  responder_ephemeral_private: string
  handshake_hash: string
  handshake_messages: string[]
  frames: Array<{ type: string; payload: string; plaintext: string; ciphertext: string }>
}

const fixturePath = '../../../../../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-kk-profile.json'
const vector = JSON.parse(readFileSync(new URL(fixturePath, import.meta.url), 'utf8')) as NoiseProfileVector

function fromHex(value: string): Uint8Array {
  return Uint8Array.from(value.match(/.{2}/g)?.map(byte => Number.parseInt(byte, 16)) ?? [])
}

function toHex(value: Uint8Array): string {
  return Array.from(value, byte => byte.toString(16).padStart(2, '0')).join('')
}

describe('Go-generated Noise KK profile vector', () => {
  it('matches fixed keys, handshake messages, hash, AUTH and encrypted DATA', () => {
    expect(vector.protocol_name).toBe('Noise_IK_25519_ChaChaPoly_SHA256')
    const initiator = new NoiseHandshake({
      initiator: true,
      staticPrivateKey: fromHex(vector.initiator_static_private),
      remoteStaticPublicKey: fromHex(vector.responder_static_public),
    }, fromHex(vector.initiator_ephemeral_private), fromHex(vector.prologue))
    const responder = new NoiseHandshake({
      initiator: false,
      staticPrivateKey: fromHex(vector.responder_static_private),
    }, fromHex(vector.responder_ephemeral_private), fromHex(vector.prologue))

    expect(toHex(x25519.getPublicKey(fromHex(vector.initiator_static_private))))
      .toBe(vector.initiator_static_public)
    expect(toHex(x25519.getPublicKey(fromHex(vector.responder_static_private))))
      .toBe(vector.responder_static_public)

    const first = initiator.writeMessage()
    expect(toHex(first)).toBe(vector.handshake_messages[0])
    expect(responder.readMessage(first)).toEqual(new Uint8Array())
    const second = responder.writeMessage()
    expect(toHex(second)).toBe(vector.handshake_messages[1])
    expect(initiator.readMessage(second)).toEqual(new Uint8Array())
    expect(toHex(initiator.handshakeHash)).toBe(vector.handshake_hash)
    expect(toHex(responder.handshakeHash)).toBe(vector.handshake_hash)

    const initTransport = initiator.split()
    const respTransport = responder.split()
    for (const frame of vector.frames) {
      const plain = fromHex(frame.plaintext)
      const ciphertext = initTransport.encrypt(plain)
      expect(toHex(ciphertext)).toBe(frame.ciphertext)
      expect(toHex(respTransport.decrypt(ciphertext))).toBe(frame.plaintext)
      expect(toHex(plain.subarray(12))).toBe(frame.payload)
    }
  })
})
