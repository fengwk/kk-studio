package fun.fengwk.kkstudio.plugin.comfyui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/** ComfyUI 响应解析边界：超范围数字按普通 JSON 解析失败处理。 */
class ComfyuiHttpTransportTest {

  /** 插件响应中的超范围数字与畸形 JSON 一样按固定解析失败报错。 */
  @Test
  void rejectsOutOfRangeNumbersLikeMalformedResponseJson() {
    IllegalArgumentException malformed = assertResponseRejected("{");
    for (String literal : new String[] {"1e99999999999", "-1e-99999999999"}) {
      IllegalArgumentException error = assertResponseRejected("{\"value\":" + literal + "}");
      assertEquals(malformed.getClass(), error.getClass());
      assertEquals(malformed.getMessage(), error.getMessage());
      assertEquals("cannot parse ComfyUI JSON response", error.getMessage());
    }
  }

  private static IllegalArgumentException assertResponseRejected(String body) {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    PluginHttpClient client =
        new PluginHttpClient() {
          @Override
          public void validate(URI destination) {}

          @Override
          public Response send(HttpRequest request, Duration connectTimeout) {
            return new PluginHttpClient.Response(
                200,
                HttpHeaders.of(Map.of(), (name, value) -> true),
                new ByteArrayInputStream(bytes));
          }
        };
    ComfyuiHttpTransport transport =
        new ComfyuiHttpTransport(
            "http://localhost",
            ComfyuiSettings.AuthMode.NONE,
            Duration.ofSeconds(1),
            JsonMapper.builder().build(),
            null,
            client,
            Duration.ofSeconds(1));
    return assertThrows(
        IllegalArgumentException.class, () -> transport.sendJson(transport.request("/prompt")));
  }
}
