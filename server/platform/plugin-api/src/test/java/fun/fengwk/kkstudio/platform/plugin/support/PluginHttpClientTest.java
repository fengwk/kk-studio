package fun.fengwk.kkstudio.platform.plugin.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationConfigurationException;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.Response;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;

class PluginHttpClientTest {

  /** 配置边界只报告插件名和固定的策略诊断，不传递底层异常链。 */
  @Test
  void reportsOnlyTheSafeDestinationDiagnosis() {
    String diagnosis = "Outbound destination is not allowed";
    var blocked = new DestinationException(diagnosis);
    blocked.addSuppressed(new IOException("internal diagnostic"));

    var configurationFailure = new DestinationConfigurationException("ComfyUI", blocked);

    assertEquals(diagnosis, blocked.getMessage());
    assertEquals(
        "ComfyUI baseUrl rejected by outbound policy: " + diagnosis,
        configurationFailure.getMessage());
    assertNull(configurationFailure.getCause());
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
