import { chacha20poly1305 } from '@noble/ciphers/chacha.js';
import { x25519 } from '@noble/curves/ed25519.js';
import { hkdf } from '@noble/hashes/hkdf.js';
import { sha256 } from '@noble/hashes/sha2.js';

const PROTOCOL_NAME = new TextEncoder().encode('Noise_IK_25519_ChaChaPoly_SHA256');
const DEFAULT_PROLOGUE = new TextEncoder().encode('kk-studio-mux/1');
const EMPTY = new Uint8Array();
const MAX_NONCE = (1n << 64n) - 1n;

export type NoiseOptions =
  | {
      initiator: true;
      staticPrivateKey: Uint8Array;
      remoteStaticPublicKey: Uint8Array;
    }
  | {
      initiator: false;
      staticPrivateKey: Uint8Array;
    };

function concat(...arrays: Uint8Array[]): Uint8Array {
  const result = new Uint8Array(arrays.reduce((length, array) => length + array.length, 0));
  let offset = 0;
  for (const array of arrays) {
    result.set(array, offset);
    offset += array.length;
  }
  return result;
}

function requireKeyLength(key: Uint8Array, name: string): void {
  if (key.length !== 32) {
    throw new Error(`${name} must be 32 bytes`);
  }
}

function deriveKeys(chainingKey: Uint8Array, input: Uint8Array): [Uint8Array, Uint8Array] {
  const output = hkdf(sha256, input, chainingKey, EMPTY, 64);
  try {
    return [output.slice(0, 32), output.slice(32)];
  } finally {
    output.fill(0);
  }
}

function nonceBytes(nonce: bigint): Uint8Array {
  const result = new Uint8Array(12);
  new DataView(result.buffer).setBigUint64(4, nonce, true);
  return result;
}

export class NoiseTransport {
  private sendNonce = 0n;
  private receiveNonce = 0n;
  private readonly sendKey: Uint8Array;
  private readonly receiveKey: Uint8Array;

  constructor(sendKey: Uint8Array, receiveKey: Uint8Array) {
    this.sendKey = new Uint8Array(sendKey);
    this.receiveKey = new Uint8Array(receiveKey);
  }

  clear(): void {
    this.sendKey.fill(0);
    this.receiveKey.fill(0);
    this.sendNonce = this.receiveNonce = MAX_NONCE;
  }

  encrypt(plaintext: Uint8Array): Uint8Array {
    if (this.sendNonce >= MAX_NONCE) {
      throw new Error('Noise send nonce exhausted');
    }
    const ciphertext = chacha20poly1305(this.sendKey, nonceBytes(this.sendNonce)).encrypt(plaintext);
    this.sendNonce += 1n;
    return ciphertext;
  }

  decrypt(ciphertext: Uint8Array): Uint8Array {
    if (this.receiveNonce >= MAX_NONCE) {
      throw new Error('Noise receive nonce exhausted');
    }
    const plaintext = chacha20poly1305(this.receiveKey, nonceBytes(this.receiveNonce)).decrypt(ciphertext);
    this.receiveNonce += 1n;
    return plaintext;
  }
}

export class NoiseHandshake {
  private readonly initiator: boolean;
  private readonly staticPrivateKey: Uint8Array;
  private readonly staticPublicKey: Uint8Array;
  private readonly ephemeralPrivateKey: Uint8Array;
  private remoteStatic: Uint8Array | undefined;
  private remoteEphemeral: Uint8Array | undefined;
  private chainingKey: Uint8Array;
  private hash: Uint8Array;
  private cipherKey: Uint8Array | undefined;
  private cipherNonce = 0n;
  private stage: 'initial' | 'message-one' | 'complete' | 'split' = 'initial';

  // Optional fixed ephemeral key and prologue serve interoperability vectors and key-zeroing tests; production uses defaults.
  constructor(options: NoiseOptions, ephemeralPrivateKey?: Uint8Array, prologue: Uint8Array = DEFAULT_PROLOGUE) {
    requireKeyLength(options.staticPrivateKey, 'staticPrivateKey');
    if (ephemeralPrivateKey !== undefined) {
      requireKeyLength(ephemeralPrivateKey, 'ephemeralPrivateKey');
    }
    if (options.initiator) {
      requireKeyLength(options.remoteStaticPublicKey, 'remoteStaticPublicKey');
    }
    this.initiator = options.initiator;
    this.staticPrivateKey = new Uint8Array(options.staticPrivateKey);
    this.staticPublicKey = x25519.getPublicKey(this.staticPrivateKey);
    this.ephemeralPrivateKey = ephemeralPrivateKey === undefined
      ? crypto.getRandomValues(new Uint8Array(32))
      : new Uint8Array(ephemeralPrivateKey);
    this.chainingKey = PROTOCOL_NAME.length <= 32 ? this.padProtocolName(PROTOCOL_NAME) : sha256(PROTOCOL_NAME);
    this.hash = this.chainingKey.slice();
    this.mixHash(prologue);
    if (options.initiator) {
      this.remoteStatic = options.remoteStaticPublicKey.slice();
    }
    this.mixHash(this.remoteStatic ?? this.staticPublicKey);
  }

  get remoteStaticPublicKey(): Uint8Array | undefined {
    return this.remoteStatic?.slice();
  }

  // Checked by interoperability vector tests only; production sessions never read the handshake hash.
  get handshakeHash(): Uint8Array {
    return this.hash.slice();
  }

  // Non-empty payloads serve interoperability vectors and session payload-rejection tests; production uses empty payloads.
  writeMessage(payload = EMPTY): Uint8Array {
    if (this.initiator && this.stage === 'initial') {
      const ephemeralPublicKey = x25519.getPublicKey(this.ephemeralPrivateKey);
      this.mixHash(ephemeralPublicKey);
      this.mixKey(x25519.getSharedSecret(this.ephemeralPrivateKey, this.remoteStatic!));
      const encryptedStatic = this.encryptAndHash(this.staticPublicKey);
      this.mixKey(x25519.getSharedSecret(this.staticPrivateKey, this.remoteStatic!));
      const encryptedPayload = this.encryptAndHash(payload);
      this.stage = 'message-one';
      return concat(ephemeralPublicKey, encryptedStatic, encryptedPayload);
    }
    if (!this.initiator && this.stage === 'message-one' && this.remoteEphemeral !== undefined) {
      const ephemeralPublicKey = x25519.getPublicKey(this.ephemeralPrivateKey);
      this.mixHash(ephemeralPublicKey);
      this.mixKey(x25519.getSharedSecret(this.ephemeralPrivateKey, this.remoteEphemeral));
      this.mixKey(x25519.getSharedSecret(this.ephemeralPrivateKey, this.remoteStatic!));
      const encryptedPayload = this.encryptAndHash(payload);
      this.stage = 'complete';
      return concat(ephemeralPublicKey, encryptedPayload);
    }
    throw new Error('Noise handshake cannot write a message in its current state');
  }

  readMessage(bytes: Uint8Array): Uint8Array {
    if (!this.initiator && this.stage === 'initial') {
      if (bytes.length < 96) {
        throw new Error('Noise initiator handshake message is truncated');
      }
      const ephemeral = bytes.slice(0, 32);
      this.mixHash(ephemeral);
      this.mixKey(x25519.getSharedSecret(this.staticPrivateKey, ephemeral));
      const remoteStatic = this.decryptAndHash(bytes.slice(32, 80));
      requireKeyLength(remoteStatic, 'remote static public key');
      this.remoteEphemeral = ephemeral;
      this.remoteStatic = remoteStatic;
      this.mixKey(x25519.getSharedSecret(this.staticPrivateKey, remoteStatic));
      const payload = this.decryptAndHash(bytes.subarray(80));
      this.stage = 'message-one';
      return payload;
    }
    if (this.initiator && this.stage === 'message-one') {
      if (bytes.length < 48) {
        throw new Error('Noise responder handshake message is truncated');
      }
      const ephemeral = bytes.slice(0, 32);
      this.mixHash(ephemeral);
      this.mixKey(x25519.getSharedSecret(this.ephemeralPrivateKey, ephemeral));
      this.mixKey(x25519.getSharedSecret(this.staticPrivateKey, ephemeral));
      const payload = this.decryptAndHash(bytes.subarray(32));
      this.stage = 'complete';
      return payload;
    }
    throw new Error('Noise handshake cannot read a message in its current state');
  }

  split(): NoiseTransport {
    if (this.stage !== 'complete') {
      throw new Error('Noise handshake is not complete');
    }
    const [first, second] = deriveKeys(this.chainingKey, EMPTY);
    const transport = this.initiator
      ? new NoiseTransport(first, second)
      : new NoiseTransport(second, first);
    first.fill(0);
    second.fill(0);
    this.clear();
    return transport;
  }

  clear(): void {
    this.staticPrivateKey.fill(0);
    this.ephemeralPrivateKey.fill(0);
    this.chainingKey.fill(0);
    this.cipherKey?.fill(0);
    this.stage = 'split';
  }

  private padProtocolName(name: Uint8Array): Uint8Array {
    const result = new Uint8Array(32);
    result.set(name);
    return result;
  }

  private mixHash(data: Uint8Array): void {
    this.hash = sha256(concat(this.hash, data));
  }

  private mixKey(input: Uint8Array): void {
    try {
      const [chainingKey, cipherKey] = deriveKeys(this.chainingKey, input);
      this.chainingKey.fill(0);
      this.cipherKey?.fill(0);
      this.chainingKey = chainingKey;
      this.cipherKey = cipherKey;
      this.cipherNonce = 0n;
    } finally {
      input.fill(0);
    }
  }

  private encryptAndHash(plaintext: Uint8Array): Uint8Array {
    const ciphertext = this.cipherKey === undefined
      ? plaintext.slice()
      : chacha20poly1305(this.cipherKey, nonceBytes(this.nextCipherNonce()), this.hash).encrypt(plaintext);
    this.mixHash(ciphertext);
    return ciphertext;
  }

  private decryptAndHash(ciphertext: Uint8Array): Uint8Array {
    const plaintext = this.cipherKey === undefined
      ? ciphertext.slice()
      : chacha20poly1305(this.cipherKey, nonceBytes(this.nextCipherNonce()), this.hash).decrypt(ciphertext);
    this.mixHash(ciphertext);
    return plaintext;
  }

  private nextCipherNonce(): bigint {
    if (this.cipherNonce >= MAX_NONCE) {
      throw new Error('Noise handshake nonce exhausted');
    }
    const nonce = this.cipherNonce;
    this.cipherNonce += 1n;
    return nonce;
  }
}
