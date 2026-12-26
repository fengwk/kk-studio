package fun.fengwk.kkstudio.harness.model.provider.impl.gemini;

import fun.fengwk.kkstudio.harness.model.provider.ProviderEndpoint;

import java.net.URI;
import java.nio.charset.StandardCharsets;

/** Gemini 流式生成端点路径拼接。 */
final class GeminiEndpoints {

  private GeminiEndpoints() {}

  /** 校验基础地址与模型名，按 RFC 3986 path-segment 编码模型名并追加流式 SSE 路径。 */
  static URI resolveStreamUri(String endpoint, String modelName) {
    if (modelName == null || modelName.isBlank()) {
      throw new IllegalArgumentException("modelName must not be blank");
    }
    URI base = ProviderEndpoint.parse(endpoint);
    String encodedModel = encodePathSegment(modelName.trim());
    return URI.create(base + "/models/" + encodedModel + ":streamGenerateContent?alt=sse");
  }

  private static String encodePathSegment(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    StringBuilder sb = new StringBuilder(bytes.length * 3);
    for (byte b : bytes) {
      int c = b & 0xFF;
      if (isUnreserved(c)) {
        sb.append((char) c);
      } else {
        sb.append('%');
        char hex1 = Character.forDigit((c >> 4) & 0xF, 16);
        char hex2 = Character.forDigit(c & 0xF, 16);
        sb.append(Character.toUpperCase(hex1));
        sb.append(Character.toUpperCase(hex2));
      }
    }
    return sb.toString();
  }

  private static boolean isUnreserved(int c) {
    return (c >= 'a' && c <= 'z')
        || (c >= 'A' && c <= 'Z')
        || (c >= '0' && c <= '9')
        || c == '-'
        || c == '.'
        || c == '_'
        || c == '~';
  }
}
