package fun.fengwk.kkstudio.platform.daemon.transport;

import java.security.PublicKey;
import java.security.interfaces.XECPublicKey;

/** Converts the JDK X25519 fixture's public coordinate to the 32-byte wire encoding. */
final class X25519TestKeys {

  private X25519TestKeys() {}

  static byte[] rawPublicKey(PublicKey publicKey) {
    byte[] bigEndian = ((XECPublicKey) publicKey).getU().toByteArray();
    byte[] littleEndian = new byte[32];
    for (int i = 0; i < littleEndian.length && i < bigEndian.length; i++) {
      littleEndian[i] = bigEndian[bigEndian.length - 1 - i];
    }
    return littleEndian;
  }
}
