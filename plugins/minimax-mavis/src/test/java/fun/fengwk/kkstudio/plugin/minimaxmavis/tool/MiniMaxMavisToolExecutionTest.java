package fun.fengwk.kkstudio.plugin.minimaxmavis.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.resource.PluginMediaFamily;
import fun.fengwk.kkstudio.platform.plugin.resource.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisCapability;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisClient;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisHttpRequest;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisHttpResponse;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisHttpTransport;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisRegion;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MiniMaxMavisCapabilityCache;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MiniMaxMavisCredentialPayload;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MiniMaxMavisResourceAccess;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/** Exercises the direct PluginTool SPI request and result contracts. */
class MiniMaxMavisToolExecutionTest {

  private static final String TOKEN = "mavis-execution-test-token-12345";
  private static final String CLIENT_UUID = "11111111-2222-3333-4444-555555555555";
  private static final String CATALOG =
      "{\"tools\":["
          + "{\"endpoint\":\"web_search\"},{\"endpoint\":\"extract_content_from_websites\"},"
          + "{\"endpoint\":\"images_search_and_download\"},{\"endpoint\":\"image_reverse_search\"},"
          + "{\"endpoint\":\"images_understand\"},{\"endpoint\":\"audios_understand\"},"
          + "{\"endpoint\":\"videos_understand\"},{\"endpoint\":\"listen_audio\"},"
          + "{\"endpoint\":\"get_voice_list\"},{\"endpoint\":\"synthesize_speech\"},"
          + "{\"endpoint\":\"batch_text_to_audio\"},{\"endpoint\":\"image_synthesize\"},"
          + "{\"endpoint\":\"batch_text_to_music\"},{\"endpoint\":\"submit_video_generation\"},"
          + "{\"endpoint\":\"query_video_generation\"}]}";

  private RecordingTransport transport;
  private MiniMaxMavisTool tool;

  @BeforeEach
  void setUp() {
    transport = new RecordingTransport();
    PluginCredentialSnapshot snapshot =
        new PluginCredentialSnapshot(
            UUID.randomUUID(),
            "minimax-mavis",
            MavisRegion.CN.id(),
            Instant.now().plusSeconds(3600),
            0L,
            new MiniMaxMavisCredentialPayload(TOKEN, CLIENT_UUID, Instant.now()).toJson());
    PluginCredentialAccess credentials =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            return snapshot;
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot used, String error) {
            return true;
          }
        };
    MavisClient client = new MavisClient(transport);
    tool =
        new MiniMaxMavisTool(
            MavisCapability.WEB_SEARCH,
            MavisToolDefinitions.load(MavisCapability.WEB_SEARCH),
            credentials,
            client,
            new MiniMaxMavisCapabilityCache(client),
            new MiniMaxMavisResourceAccess(null),
            new Semaphore(8));
  }

  @Test
  void definitionUsesOnlyPluginToolMetadata() {
    PluginTool.Definition definition = tool.definition();
    assertEquals("mavis_web_search", definition.name());
    assertEquals(
        MavisToolDefinitions.load(MavisCapability.WEB_SEARCH).description(),
        definition.description());
    assertEquals(
        MavisToolDefinitions.load(MavisCapability.WEB_SEARCH).inputSchema(),
        definition.inputSchema());
    assertTrue(transport.requests.isEmpty(), "Tool initialization must not call Mavis transport");
  }

  @Test
  void invalidJsonAndSchemaMismatchesAreRejectedBeforeTransport() throws InterruptedException {
    // Standalone execution must keep the validation previously applied before Harness dispatched.
    for (String json :
        List.of(
            "{",
            "[]",
            "null",
            "{} {}",
            "{}",
            "{\"query\":42}",
            "{\"query\":\"test\",\"unknown\":true}",
            "{\"query\":\"a\",\"query\":\"b\"}")) {
      PluginTool.Result result = tool.execute(new PluginTool.Request("invalid", json, null));
      assertTrue(result.error(), () -> "Expected invalid arguments: " + json);
      assertTrue(
          ((TextResultContent) result.contents().get(0)).text().startsWith("MAVIS_CALL_FAILED"));
    }
    assertTrue(transport.requests.isEmpty(), "Invalid inputs must never reach Mavis transport");
  }

  @ParameterizedTest
  @EnumSource(MavisCapability.class)
  void allCapabilitiesExecuteWithTheirDefinitionsAndTransportContract(MavisCapability capability)
      throws InterruptedException {
    MavisClient client = new MavisClient(transport);
    MiniMaxMavisCapabilityCache cache = new MiniMaxMavisCapabilityCache(client);
    MavisToolDefinition definition = MavisToolDefinitions.load(capability);
    MiniMaxMavisTool capabilityTool =
        new MiniMaxMavisTool(
            capability,
            definition,
            credentials(),
            client,
            cache,
            new MiniMaxMavisResourceAccess(new NoopGateway()),
            new Semaphore(8));
    String arguments = sampleArguments(capability);
    PluginTool.Result result =
        capabilityTool.execute(
            new PluginTool.Request("operation-" + capability.id(), arguments, null));

    PluginTool.Definition exposedDefinition = capabilityTool.definition();
    assertEquals(capability.toolName(), exposedDefinition.name());
    assertEquals(definition.description(), exposedDefinition.description());
    assertEquals(definition.inputSchema(), exposedDefinition.inputSchema());
    assertFalse(result.error(), () -> "Tool failed for " + capability + ": " + result);
    assertFalse(result.contents().isEmpty());
    if (stagesMedia(capability)) {
      assertInstanceOf(ResourceResultContent.class, result.contents().get(0));
    } else {
      assertInstanceOf(JsonResultContent.class, result.contents().get(0));
    }

    assertEquals(2, transport.requests.size());
    MavisHttpRequest catalog = transport.requests.get(0);
    assertEquals("GET", catalog.method());
    assertEquals("https://agent.minimaxi.com/mavis/api/v1/mcp/tools", catalog.url());
    assertEquals("Bearer " + TOKEN, catalog.headers().get("Authorization"));

    MavisHttpRequest invocation = transport.requests.get(1);
    assertEquals("POST", invocation.method());
    assertEquals(
        "https://agent.minimaxi.com/mavis/api/v1/mcp/" + capability.endpoint(), invocation.url());
    assertEquals("Bearer " + TOKEN, invocation.headers().get("Authorization"));
    assertEquals(arguments, invocation.body());
  }

  @Test
  void capabilityCatalogIsReusedWithinTtl() throws InterruptedException {
    MavisClient client = new MavisClient(transport);
    MiniMaxMavisCapabilityCache cache = new MiniMaxMavisCapabilityCache(client);

    for (MavisCapability capability :
        List.of(MavisCapability.WEB_SEARCH, MavisCapability.LIST_VOICES)) {
      MiniMaxMavisTool capabilityTool =
          new MiniMaxMavisTool(
              capability,
              MavisToolDefinitions.load(capability),
              credentials(),
              client,
              cache,
              new MiniMaxMavisResourceAccess(new NoopGateway()),
              new Semaphore(8));
      PluginTool.Result result =
          capabilityTool.execute(
              new PluginTool.Request(
                  "catalog-cache-" + capability.id(), sampleArguments(capability), null));
      assertFalse(result.error(), () -> "Tool failed for " + capability + ": " + result);
    }

    assertEquals(3, transport.requests.size());
    assertEquals("/mavis/api/v1/mcp/tools", URI.create(transport.requests.get(0).url()).getPath());
    assertEquals(
        "/mavis/api/v1/mcp/web_search", URI.create(transport.requests.get(1).url()).getPath());
    assertEquals(
        "/mavis/api/v1/mcp/get_voice_list", URI.create(transport.requests.get(2).url()).getPath());
    assertEquals(
        1,
        transport.requests.stream()
            .filter(request -> request.url().endsWith("/mavis/api/v1/mcp/tools"))
            .count());
  }

  private PluginCredentialAccess credentials() {
    PluginCredentialSnapshot snapshot =
        new PluginCredentialSnapshot(
            UUID.randomUUID(),
            "minimax-mavis",
            MavisRegion.CN.id(),
            Instant.now().plusSeconds(3600),
            0L,
            new MiniMaxMavisCredentialPayload(TOKEN, CLIENT_UUID, Instant.now()).toJson());
    return new PluginCredentialAccess() {
      @Override
      public PluginCredentialSnapshot resolve() {
        return snapshot;
      }

      @Override
      public boolean rejectUsed(PluginCredentialSnapshot used, String error) {
        return true;
      }
    };
  }

  private static String sampleArguments(MavisCapability capability) {
    return switch (capability) {
      case WEB_SEARCH -> "{\"query\":\"test query\"}";
      case EXTRACT_WEB -> "{\"prompt\":\"summarize\",\"urls\":[\"https://example.com/page\"]}";
      case IMAGE_SEARCH -> "{\"queries\":[\"cat image\"]}";
      case REVERSE_IMAGE -> "{\"image\":\"https://example.com/cat.jpg\"}";
      case UNDERSTAND_IMAGE -> "{\"inputs\":[\"https://example.com/cat.jpg\"]}";
      case UNDERSTAND_AUDIO -> "{\"inputs\":[\"https://example.com/sound.mp3\"]}";
      case UNDERSTAND_VIDEO -> "{\"inputs\":[\"https://example.com/clip.mp4\"]}";
      case ASR -> "{\"input\":\"https://example.com/speech.mp3\"}";
      case LIST_VOICES -> "{}";
      case TTS -> "{\"text\":\"Hello world speech\"}";
      case TTS_BATCH -> "{\"requests\":[{\"text\":\"Batch voice synthesis\"}]}";
      case GENERATE_IMAGE -> "{\"prompt\":\"A peaceful morning scene\"}";
      case GENERATE_MUSIC -> "{\"prompt\":\"A soft jazz tune\"}";
      case SUBMIT_VIDEO -> "{\"duration\":5,\"model\":\"MiniMax-H3\",\"prompt\":\"sunset over ocean\"}";
      case QUERY_VIDEO -> "{\"model\":\"MiniMax-H3\",\"task_id\":\"task-abc-123\"}";
    };
  }

  private static boolean stagesMedia(MavisCapability capability) {
    return switch (capability) {
      case TTS,
          TTS_BATCH,
          GENERATE_IMAGE,
          GENERATE_MUSIC,
          IMAGE_SEARCH,
          REVERSE_IMAGE,
          QUERY_VIDEO -> true;
      default -> false;
    };
  }

  private static final class RecordingTransport extends MavisHttpTransport {
    private RecordingTransport() {
      super(mock(PluginHttpClient.class));
    }

    private final List<MavisHttpRequest> requests = new ArrayList<>();

    @Override
    public MavisHttpResponse send(MavisHttpRequest request) {
      requests.add(request);
      if (request.url().endsWith("/mavis/api/v1/mcp/tools")) {
        return new MavisHttpResponse(200, CATALOG);
      }
      return new MavisHttpResponse(
          200,
          "{\"base_resp\":{\"status_code\":0,\"status_msg\":\"ok\"},"
              + "\"media_url\":\"https://cdn.example/media.bin\",\"result\":\"success\"}");
    }
  }

  private static final class NoopGateway implements PluginResourceGateway {

    @Override
    public URI resolveSessionResource(UUID sessionId, String resourceUri) {
      return URI.create("https://stage.example/resource");
    }

    @Override
    public ResourceRef stageRemoteMedia(
        URI remoteUri, PluginMediaFamily family, String name, Runnable beforeRequest) {
      beforeRequest.run();
      return new ResourceRef(
          "blob-upload:11111111-2222-3333-4444-555555555555",
          "application/octet-stream",
          name,
          1L,
          "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
    }
  }
}
