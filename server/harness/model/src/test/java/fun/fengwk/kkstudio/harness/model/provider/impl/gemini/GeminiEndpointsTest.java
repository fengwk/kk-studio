package fun.fengwk.kkstudio.harness.model.provider.impl.gemini;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.net.URI;

/** Gemini 流式端点路径拼接与模型名编码单元测试。 */
class GeminiEndpointsTest {

  @Test
  void preservesIpv6PortAndEscapedBasePath() {
    assertEquals(
        "http://[::1]:8080/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
        GeminiEndpoints.resolveStreamUri("http://[::1]:8080/v1beta/", "gemini-2.5-flash")
            .toString());
    assertEquals(
        "https://example.com:8443/api/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
        GeminiEndpoints.resolveStreamUri("https://example.com:8443/api///", "gemini-2.5-flash")
            .toString());
    assertEquals(
        "https://example.com/api%20v1/models/gemini-1.5:streamGenerateContent?alt=sse",
        GeminiEndpoints.resolveStreamUri("https://example.com/api%20v1/", "gemini-1.5").toString());
  }

  @Test
  void encodesModelNameAsRfc3986PathSegmentAndAppendsAltSse() {
    URI unreserved =
        GeminiEndpoints.resolveStreamUri(
            "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash_v1.0~rc");
    assertEquals(
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash_v1.0~rc:streamGenerateContent?alt=sse",
        unreserved.toString());

    URI encoded =
        GeminiEndpoints.resolveStreamUri(
            "https://example.com/api", "tunedModels/my custom:model+v1*测试");
    assertEquals(
        "https://example.com/api/models/tunedModels%2Fmy%20custom%3Amodel%2Bv1%2A%E6%B5%8B%E8%AF%95:streamGenerateContent?alt=sse",
        encoded.toString());
    assertFalse(encoded.toString().contains("key="));
  }

  @Test
  void rejectsBlankModelName() {
    assertEquals(
        "modelName must not be blank",
        assertThrows(
                IllegalArgumentException.class,
                () -> GeminiEndpoints.resolveStreamUri("https://example.com", null))
            .getMessage());
    assertEquals(
        "modelName must not be blank",
        assertThrows(
                IllegalArgumentException.class,
                () -> GeminiEndpoints.resolveStreamUri("https://example.com", "   "))
            .getMessage());
  }
}
