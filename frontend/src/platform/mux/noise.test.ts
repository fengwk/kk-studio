import { readFileSync } from 'node:fs';
import { x25519 } from '@noble/curves/ed25519.js';
import { describe, expect, it } from 'vitest';
import { NoiseHandshake } from './noise';

interface NoiseVector {
  protocol_name: string;
  init_prologue: string;
  init_static: string;
  init_ephemeral: string;
  init_remote_static: string;
  resp_prologue: string;
  resp_static: string;
  resp_ephemeral: string;
  handshake_hash: string;
  messages: Array<{ payload: string; ciphertext: string }>;
}

const goldenPath = '../mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-ik-cacophony.json';
const golden = JSON.parse(readFileSync(goldenPath, 'utf8')) as { vectors: NoiseVector[] };

function fromHex(value: string): Uint8Array {
  return Uint8Array.from(value.match(/.{2}/g)?.map((byte) => Number.parseInt(byte, 16)) ?? []);
}

function toHex(value: Uint8Array): string {
  return Array.from(value, (byte) => byte.toString(16).padStart(2, '0')).join('');
}

describe('Noise IK', () => {
  it('matches the cacophony handshake hash and transport vectors', () => {
    for (const vector of golden.vectors) {
      expect(vector.protocol_name).toBe('Noise_IK_25519_ChaChaPoly_SHA256');
      const initiator = new NoiseHandshake(
        {
          initiator: true,
          staticPrivateKey: fromHex(vector.init_static),
          remoteStaticPublicKey: fromHex(vector.init_remote_static),
        },
        fromHex(vector.init_ephemeral),
        fromHex(vector.init_prologue),
      );
      const responder = new NoiseHandshake(
        { initiator: false, staticPrivateKey: fromHex(vector.resp_static) },
        fromHex(vector.resp_ephemeral),
        fromHex(vector.resp_prologue),
      );

      const [first, second, ...transport] = vector.messages;
      const firstMessage = initiator.writeMessage(fromHex(first.payload));
      expect(toHex(firstMessage)).toBe(first.ciphertext);
      expect(toHex(responder.readMessage(firstMessage))).toBe(first.payload);
      expect(toHex(responder.remoteStaticPublicKey!)).toBe(
        toHex(x25519.getPublicKey(fromHex(vector.init_static))),
      );
      const secondMessage = responder.writeMessage(fromHex(second.payload));
      expect(toHex(secondMessage)).toBe(second.ciphertext);
      expect(toHex(initiator.readMessage(secondMessage))).toBe(second.payload);
      expect(toHex(initiator.handshakeHash)).toBe(vector.handshake_hash);
      expect(toHex(responder.handshakeHash)).toBe(vector.handshake_hash);

      const initiatorTransport = initiator.split();
      const responderTransport = responder.split();
      for (const [index, message] of transport.entries()) {
        const plaintext = fromHex(message.payload);
        const sender = index % 2 === 0 ? initiatorTransport : responderTransport;
        const receiver = index % 2 === 0 ? responderTransport : initiatorTransport;
        const ciphertext = sender.encrypt(plaintext);
        expect(toHex(ciphertext)).toBe(message.ciphertext);
        expect(toHex(receiver.decrypt(ciphertext))).toBe(message.payload);
      }
    }
  });

  it('rejects truncated handshake messages and split before completion', () => {
    const initiator = new NoiseHandshake({
      initiator: true,
      staticPrivateKey: new Uint8Array(32),
      remoteStaticPublicKey: x25519.getPublicKey(new Uint8Array(32).fill(1)),
    });
    expect(() => initiator.split()).toThrow();
    initiator.writeMessage();
    expect(() => initiator.readMessage(new Uint8Array(47))).toThrow();

    const responder = new NoiseHandshake({ initiator: false, staticPrivateKey: new Uint8Array(32) });
    expect(() => responder.readMessage(new Uint8Array(95))).toThrow();
  });
});
