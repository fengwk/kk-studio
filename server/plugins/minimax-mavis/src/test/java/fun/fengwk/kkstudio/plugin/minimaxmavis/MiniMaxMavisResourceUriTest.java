package fun.fengwk.kkstudio.plugin.minimaxmavis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;

import java.net.URI;

class MiniMaxMavisResourceUriTest {

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          EXTRACT_WEB      | {"tasks":[{"url":"%s"}]}                | /tasks/0/url
          UNDERSTAND_AUDIO | {"audio_info":[{"url":"%s"}]}           | /audio_info/0/url
          UNDERSTAND_VIDEO | {"video_info":[{"url":"%s"}]}           | /video_info/0/url
          ASR              | {"audio_info":{"url":"%s"}}             | /audio_info/url
          SUBMIT_VIDEO     | {"input_image":{"url":"%s"}}            | /input_image/url
          SUBMIT_VIDEO     | {"last_frame_image":{"url":"%s"}}       | /last_frame_image/url
          SUBMIT_VIDEO     | {"reference_images":[{"url":"%s"}]}     | /reference_images/0/url
          SUBMIT_VIDEO     | {"reference_videos":[{"url":"%s"}]}     | /reference_videos/0/url
          SUBMIT_VIDEO     | {"reference_audios":[{"url":"%s"}]}     | /reference_audios/0/url
          """)
  void resolvesDeclaredUrlFields(MavisCapability capability, String json, String pointer) {
    String resource = "resource://files/12345678-1234-1234-1234-123456789abc";
    URI signedUrl = URI.create("https://example.com/blob");
    Long session = 701L;
    PluginResourceGateway gateway = mock(PluginResourceGateway.class);
    when(gateway.resolveSessionResource(session, resource)).thenReturn(signedUrl);

    JsonNode arguments = JsonMapper.builder().build().readTree(json.formatted(resource));
    JsonNode resolved =
        new MiniMaxMavisResourceAccess(gateway).resolveInputs(capability, session, arguments);

    assertEquals(signedUrl.toString(), resolved.at(pointer).textValue());
    verify(gateway).resolveSessionResource(session, resource);
  }

  /** 仅生图协议的 input_urls 经网关授权解析，提示词和公开 URL 原样保留。 */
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

    JsonNode arguments =
        mapper.readTree(
            """
            {"requests":[{"prompt":"%1$s","input_urls":["%1$s","https://example.com/a.png"]}]}
            """
                .formatted(resource));
    JsonNode resolved = access.resolveInputs(MavisCapability.GENERATE_IMAGE, session, arguments);

    assertEquals("https://example.com/blob", resolved.at("/requests/0/input_urls/0").textValue());
    assertEquals("https://example.com/a.png", resolved.at("/requests/0/input_urls/1").textValue());
    assertEquals(resource, resolved.at("/requests/0/prompt").textValue());
    assertEquals(resource, arguments.at("/requests/0/input_urls/0").textValue());
    verify(gateway).resolveSessionResource(session, resource);
  }
}
