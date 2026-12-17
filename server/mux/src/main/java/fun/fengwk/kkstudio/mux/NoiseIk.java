package fun.fengwk.kkstudio.mux;

import static fun.fengwk.kkstudio.mux.Frame.EMPTY;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPublicKeySpec;
import java.util.Arrays;

/**
 * Only the IK token sequence; the session enforces the fixed prologue and empty payload profile.
 */
final class NoiseIk {
  static final int TAG = 16;
  static final byte[] PROLOGUE = "kk-studio-mux/1".getBytes(StandardCharsets.US_ASCII);
  private static final int DH_SIZE = 32;
  private static final int FIRST_OVERHEAD = 96;
  private static final int SECOND_OVERHEAD = 48;
  private static final byte[] BASE_POINT = new byte[DH_SIZE];

  static {
    BASE_POINT[0] = 9;
  }

  private final boolean initiator;
  private final PrivateKey localStatic;
  private final PrivateKey localEphemeral;
  private byte[] remoteStatic;
  private byte[] remoteEphemeral;
  private byte[] hash;
  private byte[] chainingKey;
  private CipherState cipher;
  private int message;

  NoiseIk(
      boolean initiator,
      PrivateKey localStatic,
      PrivateKey localEphemeral,
      byte[] remoteStatic,
      byte[] prologue)
      throws GeneralSecurityException {
    this.initiator = initiator;
    this.localStatic = localStatic;
    this.localEphemeral = localEphemeral;
    this.remoteStatic = initiator ? remoteStatic.clone() : null;
    byte[] name = "Noise_IK_25519_ChaChaPoly_SHA256".getBytes(StandardCharsets.US_ASCII);
    hash = Arrays.copyOf(name, 32);
    chainingKey = hash.clone();
    mixHash(prologue);
    mixHash(initiator ? this.remoteStatic : publicKey(localStatic));
  }

  static Result handshake(
      MuxTransport carrier, boolean initiator, PrivateKey localStatic, byte[] remoteStatic)
      throws GeneralSecurityException, IOException {
    var ephemeral = KeyPairGenerator.getInstance("X25519").generateKeyPair().getPrivate();
    var noise = new NoiseIk(initiator, localStatic, ephemeral, remoteStatic, PROLOGUE);
    try {
      if (initiator) {
        Records.write(carrier.output(), noise.write(EMPTY));
      }
      byte[] record = Records.read(carrier.input());
      if (record == null || record.length != (initiator ? SECOND_OVERHEAD : FIRST_OVERHEAD)) {
        throw Frame.protocol("Invalid Noise handshake record length");
      }
      noise.read(record);
      if (!initiator) {
        Records.write(carrier.output(), noise.write(EMPTY));
      }
      return noise.split();
    } finally {
      noise.clear();
    }
  }

  byte[] write(byte[] payload) throws GeneralSecurityException {
    checkTurn(true);
    byte[] e = publicKey(localEphemeral);
    mixHash(e);
    ByteBuffer out =
        ByteBuffer.allocate((initiator ? FIRST_OVERHEAD : SECOND_OVERHEAD) + payload.length);
    out.put(e);
    if (initiator) {
      mixKey(localEphemeral, remoteStatic); // es
      out.put(encryptAndHash(publicKey(localStatic))); // s
      mixKey(localStatic, remoteStatic); // ss
    } else {
      mixKey(localEphemeral, remoteEphemeral); // ee
      mixKey(localEphemeral, remoteStatic); // se
    }
    out.put(encryptAndHash(payload));
    message++;
    return out.array();
  }

  byte[] read(byte[] input) throws GeneralSecurityException {
    checkTurn(false);
    int overhead = initiator ? SECOND_OVERHEAD : FIRST_OVERHEAD;
    if (input.length < overhead || input.length > Records.MAX_BODY) {
      throw new GeneralSecurityException("Invalid Noise message length");
    }
    remoteEphemeral = Arrays.copyOf(input, DH_SIZE);
    mixHash(remoteEphemeral);
    int offset = DH_SIZE;
    if (initiator) {
      mixKey(localEphemeral, remoteEphemeral); // ee
      mixKey(localStatic, remoteEphemeral); // se
    } else {
      mixKey(localStatic, remoteEphemeral); // es
      offset += DH_SIZE + TAG;
      remoteStatic = decryptAndHash(Arrays.copyOfRange(input, DH_SIZE, offset)); // s
      mixKey(localStatic, remoteStatic); // ss
    }
    byte[] payload = decryptAndHash(Arrays.copyOfRange(input, offset, input.length));
    message++;
    return payload;
  }

  private void checkTurn(boolean write) {
    if (message >= 2 || write != (initiator == (message == 0))) {
      throw new IllegalStateException("Wrong Noise handshake turn");
    }
  }

  Result split() throws GeneralSecurityException {
    if (message != 2) {
      throw new IllegalStateException("Incomplete Noise handshake");
    }
    byte[][] keys = hkdf(chainingKey, EMPTY);
    CipherState first = new CipherState(keys[0]);
    CipherState second = new CipherState(keys[1]);
    return new Result(initiator ? first : second, initiator ? second : first, hash, remoteStatic);
  }

  record Result(CipherState sender, CipherState receiver, byte[] hash, byte[] remoteStatic) {}

  void clear() {
    Arrays.fill(chainingKey, (byte) 0);
    if (cipher != null) {
      cipher.clear();
    }
  }

  private void mixHash(byte[] data) throws GeneralSecurityException {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    digest.update(hash);
    hash = digest.digest(data);
  }

  private void mixKey(PrivateKey privateKey, byte[] publicKey) throws GeneralSecurityException {
    byte[] secret = dh(privateKey, publicKey);
    try {
      byte[][] keys = hkdf(chainingKey, secret);
      clear();
      chainingKey = keys[0];
      cipher = new CipherState(keys[1]);
    } finally {
      Arrays.fill(secret, (byte) 0);
    }
  }

  private byte[] encryptAndHash(byte[] plain) throws GeneralSecurityException {
    byte[] ciphertext = cipher.apply(Cipher.ENCRYPT_MODE, hash, plain);
    mixHash(ciphertext);
    return ciphertext;
  }

  private byte[] decryptAndHash(byte[] ciphertext) throws GeneralSecurityException {
    byte[] plain = cipher.apply(Cipher.DECRYPT_MODE, hash, ciphertext);
    mixHash(ciphertext);
    return plain;
  }

  private static byte[][] hkdf(byte[] salt, byte[] input) throws GeneralSecurityException {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(salt, "HmacSHA256"));
    byte[] temporary = mac.doFinal(input);
    try {
      mac.init(new SecretKeySpec(temporary, "HmacSHA256"));
      byte[] first = mac.doFinal(new byte[] {1});
      mac.update(first);
      return new byte[][] {first, mac.doFinal(new byte[] {2})};
    } finally {
      Arrays.fill(temporary, (byte) 0);
    }
  }

  static byte[] publicKey(PrivateKey key) throws GeneralSecurityException {
    return dh(key, BASE_POINT);
  }

  private static byte[] dh(PrivateKey key, byte[] peer) throws GeneralSecurityException {
    // RFC 7748: raw u coordinate is little-endian; the top bit of X25519 input is ignored.
    byte[] bigEndian = new byte[DH_SIZE];
    for (int i = 0; i < DH_SIZE; i++) {
      bigEndian[DH_SIZE - 1 - i] = peer[i];
    }
    bigEndian[0] &= 0x7f;
    var spec = new XECPublicKeySpec(NamedParameterSpec.X25519, new BigInteger(1, bigEndian));
    var publicKey = KeyFactory.getInstance("X25519").generatePublic(spec);
    KeyAgreement agreement = KeyAgreement.getInstance("X25519");
    agreement.init(key);
    agreement.doPhase(publicKey, true); // SunEC rejects low-order points.
    return agreement.generateSecret();
  }

  /** One direction, used by exactly one I/O loop. Unsigned nonce -1 is reserved by Noise. */
  static final class CipherState {
    private final byte[] key;
    private long nonce;

    CipherState(byte[] key) {
      this.key = key;
    }

    byte[] encrypt(byte[] input) throws GeneralSecurityException {
      return apply(Cipher.ENCRYPT_MODE, EMPTY, input);
    }

    byte[] decrypt(byte[] input) throws GeneralSecurityException {
      return apply(Cipher.DECRYPT_MODE, EMPTY, input);
    }

    void clear() {
      Arrays.fill(key, (byte) 0);
    }

    private byte[] apply(int mode, byte[] aad, byte[] input) throws GeneralSecurityException {
      if (nonce == -1L) {
        throw new GeneralSecurityException("Noise nonce exhausted");
      }
      byte[] iv =
          ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putLong(nonce).array();
      Cipher crypt = Cipher.getInstance("ChaCha20-Poly1305");
      crypt.init(mode, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(iv));
      crypt.updateAAD(aad);
      byte[] output = crypt.doFinal(input);
      nonce++;
      return output;
    }
  }
}
