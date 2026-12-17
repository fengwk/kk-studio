import { readFileSync } from 'node:fs';
import { x25519 } from '@noble/curves/ed25519.js';
import { describe, expect, it } from 'vitest';
import { NoiseHandshake, NoiseTransport } from './noise';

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

const goldenPath = '../../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-ik-cacophony.json';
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

  it('zeroes Noise-owned secrets when replacing keys, splitting, and clearing transport keys', () => {
    const initiatorStatic = new Uint8Array(32).fill(1);
    const initiatorEphemeral = new Uint8Array(32).fill(3);
    const responderStatic = new Uint8Array(32).fill(2);
    const responderEphemeral = new Uint8Array(32).fill(4);
    const initiatorStaticCopy = initiatorStatic.slice();
    const initiatorEphemeralCopy = initiatorEphemeral.slice();
    const remoteStatic = x25519.getPublicKey(responderStatic);
    const keyMixer = new NoiseHandshake({
      initiator: true,
      staticPrivateKey: initiatorStatic,
      remoteStaticPublicKey: remoteStatic,
    });
    const keyMixerState = keyMixer as unknown as {
      chainingKey: Uint8Array;
      cipherKey: Uint8Array | undefined;
      mixKey(input: Uint8Array): void;
    };
    const firstChainingKey = keyMixerState.chainingKey;
    const firstSecret = x25519.getSharedSecret(initiatorStatic, remoteStatic);
    keyMixerState.mixKey(firstSecret);
    expect(firstSecret).toEqual(new Uint8Array(firstSecret.length));
    expect(firstChainingKey).toEqual(new Uint8Array(firstChainingKey.length));

    const replacedChainingKey = keyMixerState.chainingKey;
    const replacedCipherKey = keyMixerState.cipherKey!;
    const secondSecret = x25519.getSharedSecret(initiatorStatic, remoteStatic);
    keyMixerState.mixKey(secondSecret);
    expect(secondSecret).toEqual(new Uint8Array(secondSecret.length));
    expect(replacedChainingKey).toEqual(new Uint8Array(replacedChainingKey.length));
    expect(replacedCipherKey).toEqual(new Uint8Array(replacedCipherKey.length));

    const initiator = new NoiseHandshake(
      {
        initiator: true,
        staticPrivateKey: initiatorStatic,
        remoteStaticPublicKey: remoteStatic,
      },
      initiatorEphemeral,
    );
    const state = initiator as unknown as {
      chainingKey: Uint8Array;
      cipherKey: Uint8Array | undefined;
      staticPrivateKey: Uint8Array;
      ephemeralPrivateKey: Uint8Array;
    };
    const initialChainingKey = state.chainingKey;
    const responder = new NoiseHandshake(
      { initiator: false, staticPrivateKey: responderStatic },
      responderEphemeral,
    );
    const firstMessage = initiator.writeMessage();
    responder.readMessage(firstMessage);
    initiator.readMessage(responder.writeMessage());
    const handshakeChainingKey = state.chainingKey;
    const handshakeCipherKey = state.cipherKey!;
    const handshakeStaticKey = state.staticPrivateKey;
    const handshakeEphemeralKey = state.ephemeralPrivateKey;
    const transport = initiator.split();

    for (const material of [
      initialChainingKey,
      handshakeChainingKey,
      handshakeCipherKey,
      handshakeStaticKey,
      handshakeEphemeralKey,
    ]) {
      expect(material).toEqual(new Uint8Array(material.length));
    }
    expect(initiatorStatic).toEqual(initiatorStaticCopy);
    expect(initiatorEphemeral).toEqual(initiatorEphemeralCopy);

    const transportState = transport as unknown as { sendKey: Uint8Array; receiveKey: Uint8Array };
    const transportKeys = [transportState.sendKey, transportState.receiveKey];
    expect(transportKeys.some((key) => key.some((byte) => byte !== 0))).toBe(true);
    transport.clear();
    for (const key of transportKeys) {
      expect(key).toEqual(new Uint8Array(key.length));
    }
  });

  it('does not zero keys passed to the transport constructor', () => {
    const sendKey = new Uint8Array(32).fill(5);
    const receiveKey = new Uint8Array(32).fill(6);
    const sendKeyCopy = sendKey.slice();
    const receiveKeyCopy = receiveKey.slice();
    const transport = new NoiseTransport(sendKey, receiveKey);
    const state = transport as unknown as { sendKey: Uint8Array; receiveKey: Uint8Array };

    transport.clear();

    expect(state.sendKey).toEqual(new Uint8Array(32));
    expect(state.receiveKey).toEqual(new Uint8Array(32));
    expect(sendKey).toEqual(sendKeyCopy);
    expect(receiveKey).toEqual(receiveKeyCopy);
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
