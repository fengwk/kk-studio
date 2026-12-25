package fun.fengwk.kkstudio.platform.plugin.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.RequestNotSentException;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.Response;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;

class PluginHttpClientTest {

  /** 目标被拒绝属于请求没有发出，只携带固定诊断，不附带可能含地址或远端文本的底层原因。 */
  @Test
  void destinationFailureCarriesOnlyTheFixedDiagnosis() {
    RequestNotSentException failure =
        new DestinationException("Outbound destination is not allowed");

    assertEquals("Outbound destination is not allowed", failure.getMessage());
    assertNull(failure.getCause());
  }

  /** 插件应收到原始状态和重定向头，并能直接使用由调用方关闭的响应体流。 */
  @Test
  void exposesStatusHeadersAndOriginalBodyStream() throws IOException {
    HttpHeaders headers =
        HttpHeaders.of(Map.of("Location", List.of("/next")), (name, value) -> true);
    var body = new ByteArrayInputStream(new byte[] {7, 8});
    var response = new Response(302, headers, body);

    assertEquals(302, response.statusCode());
    assertEquals("/next", response.headers().firstValue("location").orElseThrow());
    try (var stream = response.body()) {
      assertSame(body, stream);
      assertEquals(7, stream.read());
    }
  }
}
