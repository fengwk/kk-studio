package fun.fengwk.kkstudio.platform.catalog.skill;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

/** 与 Daemon 对外部文本的判定保持一致：严格 UTF-8 与 Unicode 空白裁剪。 */
final class SkillSourceText {

  private SkillSourceText() {}

  static String decodeUtf8(byte[] data) throws CharacterCodingException {
    return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
  }

  static int utf8Length(String value) {
    return value.getBytes(StandardCharsets.UTF_8).length;
  }

  /** {@link String#strip()} 不处理不换行空格，而 Daemon 会裁掉它。 */
  static String trim(String value) {
    int start = 0;
    int end = value.length();
    while (start < end && isWhitespace(value.charAt(start))) {
      start++;
    }
    while (end > start && isWhitespace(value.charAt(end - 1))) {
      end--;
    }
    return value.substring(start, end);
  }

  static boolean isWhitespace(int c) {
    return c >= '\t' && c <= '\r' || c == 0x85 || Character.isSpaceChar(c);
  }
}
