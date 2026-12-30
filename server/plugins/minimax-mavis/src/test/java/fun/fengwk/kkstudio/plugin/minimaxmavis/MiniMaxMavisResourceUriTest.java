package fun.fengwk.kkstudio.plugin.minimaxmavis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;

import java.net.URI;

class MiniMaxMavisResourceUriTest {

  /** 顶层与嵌套数组中的 Resource URI 都经网关授权解析，其他取值原样保留。 */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "resource://files/12345678-1234-1234-1234-123456789abc",
        "blob-upload:9007199254740993"
      })
  void resolvesNestedResourcesAndKeepsPlainValues(String resource) {
    PluginResourceGateway gateway = mock(PluginResourceGateway.class);
    MiniMaxMavisResourceAccess access = new MiniMaxMavisResourceAccess(gateway);
    JsonMapper mapper = JsonMapper.builder().build();
    Long session = 701L;
    when(gateway.resolveSessionResource(session, resource))
        .thenReturn(URI.create("https://example.com/blob"));

    JsonNode resolved =
        access.resolveInputs(
            session,
            mapper.readTree(
                "{\"input\":[[\"" + resource + "\"]],\"plain\":\"https://example.com/a.png\"}"));

    assertEquals("https://example.com/blob", resolved.get("input").get(0).get(0).textValue());
    assertEquals("https://example.com/a.png", resolved.get("plain").textValue());
    verify(gateway).resolveSessionResource(session, resource);
  }
}
