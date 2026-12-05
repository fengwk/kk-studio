package fun.fengwk.kkstudio.platform.environment;

import fun.fengwk.kkstudio.common.hash.Sha256;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

/** Environment 注册凭证和绑定码共用随机生成与 SHA-256 摘要格式；数据库不存明文。 */
public final class RegistrationTokens {

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final Pattern CREDENTIAL = Pattern.compile("[A-Za-z0-9_-]{43}");
  private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");

  private RegistrationTokens() {}

  /** 生成新的明文凭证。 */
  public static String generate() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  static boolean isCredential(String value) {
    return value != null && value.length() == 43 && CREDENTIAL.matcher(value).matches();
  }

  /** 明文凭证的规范摘要：UTF-8 的 SHA-256，小写十六进制。 */
  public static String hash(String token) {
    return Sha256.hex(token);
  }

  /** 摘要是否为规范形态（64 位小写十六进制）。 */
  public static boolean isHash(String value) {
    return value != null && HASH.matcher(value).matches();
  }
}
