package fun.fengwk.kkstudio.plugin.opencli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionBinding;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenOutput;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenReference;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionNotSubmittedException;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionOutputSpec;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionResourceStream;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionUnknownException;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonBool;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonNumber;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonObject;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonText;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.Execution;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.ExecutionResource;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.ExecutionStatus;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.HubResourceStream;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.UploadedResource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/** Adapter golden argv、checkpoint 恢复、provider 状态和流式 materialize 契约。 */
class OpenCliCanvasFunctionAdaptersTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  private static final JsonNode REAL_CLI_COMMANDS = loadRealCliCommands();
  private static final List<String> REAL_CLI_RESERVED_OPTIONS =
      List.of(
          "--profile",
          "--format",
          "--site-session",
          "--keep-tab",
          "--window",
          "--trace",
          "--verbose",
          "--help",
          "--version",
          "-f",
          "-v",
          "-h",
          "-V");
  private static final UUID CANVAS = new UUID(0L, 1L);
  private static final UUID SPACE = new UUID(0L, 4L);
  private static final UUID NODE = new UUID(0L, 2L);
  private static final UUID REQUEST = new UUID(0L, 3L);
  private static final UUID TARGET = new UUID(0L, 900L);
  private static final UUID RESOURCE_100 = new UUID(0L, 100L);
  private static final UUID RESOURCE_101 = new UUID(0L, 101L);
  private static final UUID RESOURCE_102 = new UUID(0L, 102L);

  @Test
  void disabledAdaptersStillDeclareFunctionsWithoutLeakingConfiguration() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter gpt =
        new GptImage2CanvasFunctionAdapter(OpenCliTestSettings.defaults(), client);
    SeedanceCanvasFunctionAdapter seedance =
        new SeedanceCanvasFunctionAdapter(
            OpenCliTestSettings.defaults(), client, MAPPER, ignored -> {});

    assertFalse(gpt.enabled());
    assertEquals(1, gpt.functions().size());
    assertEquals("GPT Image 2 generation is disabled", gpt.unavailableReason());
    assertFalse(seedance.enabled());
    assertEquals(4, seedance.functions().size());
    assertEquals("Seedance generation is disabled", seedance.unavailableReason());

    OpenCliSettings globalDisabled =
        OpenCliTestSettings.parse(
            "{\"gptImage2\":{\"paidEnabled\":true},"
                + "\"seedance\":{\"enabled\":true,\"workspaceId\":\"workspace-1\",\"retry\":2}}");
    GptImage2CanvasFunctionAdapter gptGlobalDisabled =
        new GptImage2CanvasFunctionAdapter(globalDisabled, client);
    SeedanceCanvasFunctionAdapter seedanceGlobalDisabled =
        new SeedanceCanvasFunctionAdapter(globalDisabled, client, MAPPER, ignored -> {});
    assertFalse(gptGlobalDisabled.enabled());
    assertEquals("GPT Image 2 generation is disabled", gptGlobalDisabled.unavailableReason());
    assertFalse(seedanceGlobalDisabled.enabled());
    assertEquals("Seedance generation is disabled", seedanceGlobalDisabled.unavailableReason());

    OpenCliSettings seedanceDisabled =
        OpenCliTestSettings.parse(
            "{\"enabled\":true,\"baseUrl\":\"http://hub.local\","
                + "\"gptImage2\":{\"paidEnabled\":true}}");
    SeedanceCanvasFunctionAdapter seedanceDisabledAdapter =
        new SeedanceCanvasFunctionAdapter(seedanceDisabled, client, MAPPER, ignored -> {});
    assertFalse(seedanceDisabledAdapter.enabled());
    assertEquals("Seedance generation is disabled", seedanceDisabledAdapter.unavailableReason());

    GptImage2CanvasFunctionAdapter gptEnabled = gptAdapter(client);
    SeedanceCanvasFunctionAdapter seedanceEnabled = seedanceAdapter(client, ignored -> {});
    assertTrue(gptEnabled.enabled());
    assertNull(gptEnabled.unavailableReason());
    assertTrue(seedanceEnabled.enabled());
    assertNull(seedanceEnabled.unavailableReason());

    SeedanceCanvasFunctionAdapter twoArgSeedance =
        new SeedanceCanvasFunctionAdapter(OpenCliTestSettings.defaults(), client);
    assertFalse(twoArgSeedance.enabled());
  }

  @Test
  void gptImageUploadsInManifestOrderRendersGoldenArgvAndMaterializesExactlyOneImage() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
    CanvasFunctionDefinition definition = adapter.functions().get(0);
    assertEquals("gpt-image-2", definition.name());
    assertEquals("GPT Image 2", definition.description());
    assertEquals(
        List.of(CanvasFunctionOutputSpec.of(CanvasResourceKind.IMAGE)), definition.outputs());
    assertEquals(20, definition.referencePolicy().maxReferences());

    CanvasFunctionFrozenReference first = image(10L, 0, 100L, "first.png");
    CanvasFunctionFrozenReference second = image(11L, 0, 101L, "second.png");
    CanvasFunctionFrozenRun run =
        run(
            definition,
            "Put [Reference image 2] behind [Reference image 1]",
            Map.of("ratio", "16:9"),
            List.of(first, second),
            "QUEUED",
            Map.of());
    when(client.upload(anyString(), anyString(), anyLong(), any(InputStream.class)))
        .thenReturn(
            new UploadedResource("/resources/date/upload/first.png"),
            new UploadedResource("/resources/date/upload/second.png"));
    ExecutionResource output =
        new ExecutionResource(
            "output.png", "image/png", 4L, null, "/api/resources/date/execution/output.png");
    Execution succeeded =
        new Execution("gpt-exec", ExecutionStatus.SUCCEEDED, "", "", List.of(output), true);
    when(client.execute(any(), anyLong())).thenReturn(succeeded);
    when(client.getExecution("gpt-exec", 0)).thenReturn(succeeded);
    when(client.openResource(output))
        .thenReturn(
            new HubResourceStream(
                new ByteArrayInputStream(new byte[] {1, 2, 3, 4}), 4L, "image/png"));
    RecordingContext context =
        new RecordingContext(Map.of(RESOURCE_100, bytes(100), RESOURCE_101, bytes(101)));

    adapter.submit(context, run);
    Map<String, Object> submittedState = context.lastAdapterState;
    assertEquals("http://hub.local/", submittedState.get(OpenCliAdapterState.HUB_ORIGIN));
    CanvasFunctionFrozenRun submittedRun =
        new CanvasFunctionFrozenRun(
            CANVAS,
            SPACE,
            NODE,
            "output",
            REQUEST,
            binding(definition),
            run.args(),
            run.manifest(),
            run.outputs(),
            CanvasFunctionSubmitState.SUBMITTED,
            "GPT_IMAGE_POLLING",
            submittedState);

    assertEquals(List.of(TARGET), adapter.execute(context, submittedRun));

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<String>> argv = ArgumentCaptor.forClass(List.class);
    verify(client).execute(argv.capture(), anyLong());
    List<String> tokens = argv.getValue();
    assertEquals("chatgpt-agent", tokens.get(0));
    assertEquals("ask", tokens.get(1));
    assertTrue(tokens.get(2).contains("Use GPT Image 2"));
    assertTrue(tokens.get(2).contains("exactly one image"));
    assertTrue(tokens.get(2).contains("Put [Reference image 2] behind [Reference image 1]"));
    assertEquals(
        List.of(
            "--file",
            "/resources/date/upload/first.png",
            "--file",
            "/resources/date/upload/second.png",
            "--timeout",
            "900"),
        tokens.subList(3, tokens.size()));
    assertNoHubManagedArguments(tokens);
    validateRealCliArgv(tokens);
    assertEquals(List.of(RESOURCE_100, RESOURCE_101), context.openedResourceIds);
    assertEquals("GPT_IMAGE_MATERIALIZING", context.stages.get(context.stages.size() - 1));
    assertArrayEquals(new byte[] {1, 2, 3, 4}, context.materialized);
  }

  @Test
  void gptImageRefusesUnknownSubmittingOutcomeAndNonSingleImageOutput() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
    CanvasFunctionFrozenRun unknown =
        run(
            adapter.functions().get(0),
            "draw",
            Map.of("ratio", "auto"),
            List.of(),
            "GPT_IMAGE_SUBMITTING",
            Map.of(OpenCliAdapterState.HUB_ORIGIN, "http://hub.local/"));
    CanvasFunctionUnknownException error =
        assertThrows(
            CanvasFunctionUnknownException.class,
            () -> adapter.execute(new RecordingContext(Map.of()), unknown));
    assertTrue(error.getMessage().contains("outcome unknown"));
    verify(client, never()).execute(any(), anyLong());

    OpenCliHubClient secondClient = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter secondAdapter = gptAdapter(secondClient);
    CanvasFunctionFrozenRun run =
        run(
            secondAdapter.functions().get(0),
            "draw",
            Map.of("ratio", "auto"),
            List.of(),
            "GPT_IMAGE_POLLING",
            Map.of("executionId", "bad", "uploads", List.of()));
    Execution bad =
        new Execution(
            "bad",
            ExecutionStatus.SUCCEEDED,
            "",
            "",
            List.of(
                new ExecutionResource("a.png", "image/png", 1L, null, "/api/resources/a"),
                new ExecutionResource("b.png", "image/png", 1L, null, "/api/resources/b")),
            true);
    when(secondClient.getExecution("bad", 0)).thenReturn(bad);
    assertThrows(
        OpenCliHubException.class,
        () -> secondAdapter.execute(new RecordingContext(Map.of()), run));
  }

  @Test
  void adaptersNeverEchoProviderFailureIntoUnknownResolution() {
    // 提交时从 Hub 抛出的失败可能含 URL/凭据；UNKNOWN 决议只保留固定文案，不带原始 message/cause。
    String marker = "https://user:s3cr3t@hub.test/exec?token=abcdef";
    Map<UUID, byte[]> inputs = Map.of(RESOURCE_100, bytes(1));

    OpenCliHubClient gptClient = mock(OpenCliHubClient.class);
    when(gptClient.upload(anyString(), anyString(), anyLong(), any(InputStream.class)))
        .thenReturn(new UploadedResource("/resources/u/a.png"));
    when(gptClient.execute(any(), anyLong()))
        .thenThrow(new OpenCliHubException("OpenCLI Hub request failed: " + marker));
    GptImage2CanvasFunctionAdapter gpt = gptAdapter(gptClient);
    CanvasFunctionFrozenRun gptRun =
        run(
            gpt.functions().get(0),
            "draw",
            Map.of("ratio", "auto"),
            List.of(image(10L, 0, 100L, "a.png")),
            "QUEUED",
            Map.of());
    CanvasFunctionUnknownException gptError =
        assertThrows(
            CanvasFunctionUnknownException.class,
            () -> gpt.submit(new RecordingContext(inputs), gptRun));
    assertTrue(gptError.getMessage().contains("outcome unknown"));
    assertFalse(gptError.getMessage().contains("s3cr3t"));
    assertNull(gptError.getCause());

    OpenCliHubClient seedanceClient = mock(OpenCliHubClient.class);
    when(seedanceClient.upload(anyString(), anyString(), anyLong(), any(InputStream.class)))
        .thenReturn(new UploadedResource("/resources/u/a.png"));
    when(seedanceClient.execute(any(), anyLong()))
        .thenThrow(new OpenCliHubException("OpenCLI Hub request failed: " + marker));
    SeedanceCanvasFunctionAdapter seedance = seedanceAdapter(seedanceClient, ignored -> {});
    CanvasFunctionFrozenRun seedanceRun =
        run(
            seedance.functions().get(0),
            "draw",
            Map.of("ratio", "16:9", "duration", 5),
            List.of(image(10L, 0, 100L, "a.png")),
            "QUEUED",
            Map.of());
    CanvasFunctionUnknownException seedanceError =
        assertThrows(
            CanvasFunctionUnknownException.class,
            () -> seedance.submit(new RecordingContext(inputs), seedanceRun));
    assertTrue(seedanceError.getMessage().contains("outcome unknown"));
    assertFalse(seedanceError.getMessage().contains("s3cr3t"));
    assertNull(seedanceError.getCause());
  }

  @Test
  void gptImageRecoveryReusesUploadsAndExecutionAndCancelIsBestEffortPendingOnly() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
    ExecutionResource output =
        new ExecutionResource("x.png", "image/png", 1L, null, "/api/resources/x.png");
    Execution success =
        new Execution("existing", ExecutionStatus.SUCCEEDED, "", "", List.of(output), true);
    when(client.getExecution("existing", 0)).thenReturn(success);
    when(client.openResource(output))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {7}), 1L, "image/png"));
    Map<String, Object> state = new LinkedHashMap<>();
    state.put("executionId", "existing");
    state.put(
        "uploads",
        List.of(
            Map.of(
                "resourceId",
                RESOURCE_100.toString(),
                "resourcePath",
                "/resources/date/upload/x.png")));
    CanvasFunctionFrozenRun run =
        run(
            adapter.functions().get(0),
            "use it",
            Map.of("ratio", "1:1"),
            List.of(image(10L, 0, 100L, "x.png")),
            "GPT_IMAGE_POLLING",
            state);

    assertEquals(List.of(TARGET), adapter.execute(new RecordingContext(Map.of()), run));
    verify(client, never()).upload(anyString(), anyString(), anyLong(), any(InputStream.class));
    verify(client, never()).execute(any(), anyLong());
    adapter.cancel(run);
    verify(client).cancelPendingBestEffort("existing");
  }

  @Test
  void gptImageRecoveryRejectsDecodedDotSegmentsInCheckpointResourcePath() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
    Map<String, Object> state = new LinkedHashMap<>();
    state.put("executionId", "existing");
    state.put(
        "uploads",
        List.of(
            Map.of(
                "resourceId",
                RESOURCE_100.toString(),
                "resourcePath",
                "/resources/safe/%2e%2e/outside.png")));
    CanvasFunctionFrozenRun run =
        run(
            adapter.functions().get(0),
            "use it",
            Map.of("ratio", "1:1"),
            List.of(image(10L, 0, 100L, "x.png")),
            "GPT_IMAGE_POLLING",
            state);

    assertThrows(
        IllegalArgumentException.class, () -> adapter.execute(new RecordingContext(Map.of()), run));
    verify(client, never()).getExecution(anyString(), anyInt());
  }

  @Test
  void seedanceUsesExactModelsMetadataPromptArgvAndNonTightStatusPolling() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    List<Long> sleeps = new ArrayList<>();
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, sleeps::add);
    assertEquals(
        List.of("seedance2.0", "seedance2.0fast", "seedance2.0_vip", "seedance2.0fast_vip"),
        adapter.functions().stream().map(CanvasFunctionDefinition::name).toList());
    assertTrue(
        adapter.functions().stream()
            .allMatch(
                def ->
                    def.outputs().size() == 1
                        && def.outputs().get(0).kind() == CanvasResourceKind.VIDEO));

    CanvasFunctionFrozenReference image = image(10L, 0, 100L, "image.png");
    CanvasFunctionFrozenReference video =
        reference(11L, 0, 101L, CanvasResourceKind.VIDEO, "video.mp4", "video/mp4", 2000L);
    CanvasFunctionFrozenReference audio =
        reference(12L, 0, 102L, CanvasResourceKind.AUDIO, "audio.mp3", "audio/mpeg", 3000L);
    CanvasFunctionFrozenRun run =
        run(
            adapter.functions().get(1),
            "Start @视频1 then @图片1 with @音频1",
            Map.of("ratio", "9:16", "duration", 4),
            List.of(image, video, audio),
            "QUEUED",
            Map.of());
    when(client.upload(anyString(), anyString(), anyLong(), any(InputStream.class)))
        .thenReturn(
            new UploadedResource("/resources/u/image.png"),
            new UploadedResource("/resources/u/video.mp4"),
            new UploadedResource("/resources/u/audio.mp3"));
    when(client.execute(any(), anyLong()))
        .thenReturn(
            new Execution("submit", ExecutionStatus.PENDING, "", "", List.of(), true),
            new Execution("status-1", ExecutionStatus.PENDING, "", "", List.of(), true),
            new Execution("status-2", ExecutionStatus.PENDING, "", "", List.of(), true));
    when(client.getExecution("submit", 0))
        .thenReturn(
            new Execution(
                "submit",
                ExecutionStatus.SUCCEEDED,
                """
                [{"status":"submitted","submitted":true}]
                """,
                "",
                List.of(),
                true));
    when(client.getExecution("status-1", 0))
        .thenReturn(
            new Execution(
                "status-1",
                ExecutionStatus.SUCCEEDED,
                """
                [{"status":"generating","downloaded":false}]
                """,
                "",
                List.of(),
                true));
    ExecutionResource output =
        new ExecutionResource("video.mp4", "video/mp4", 3L, null, "/api/resources/video.mp4");
    when(client.getExecution("status-2", 0))
        .thenReturn(
            new Execution(
                "status-2",
                ExecutionStatus.SUCCEEDED,
                """
                [{"status":"ready","downloaded":true}]
                """,
                "",
                List.of(output),
                true));
    when(client.openResource(output))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {4, 5, 6}), 3L, "video/mp4"));
    RecordingContext context =
        new RecordingContext(
            Map.of(RESOURCE_100, bytes(1), RESOURCE_101, bytes(2), RESOURCE_102, bytes(3)));

    adapter.submit(context, run);
    Map<String, Object> submittedState = context.lastAdapterState;
    assertEquals("http://hub.local/", submittedState.get(OpenCliAdapterState.HUB_ORIGIN));
    String assetId = (String) submittedState.get(OpenCliAdapterState.ASSET_ID);
    assertTrue(assetId.matches("[0-9a-f]{16}"));
    CanvasFunctionFrozenRun submittedRun =
        new CanvasFunctionFrozenRun(
            CANVAS,
            SPACE,
            NODE,
            "output",
            REQUEST,
            binding(adapter.functions().get(1)),
            run.args(),
            run.manifest(),
            run.outputs(),
            CanvasFunctionSubmitState.SUBMITTED,
            "SEEDANCE_STATUS_WAITING",
            submittedState);

    assertEquals(List.of(TARGET), adapter.execute(context, submittedRun));

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<String>> argv = ArgumentCaptor.forClass(List.class);
    verify(client, times(3)).execute(argv.capture(), anyLong());
    assertEquals(
        List.of(
            "jimeng-agent",
            "video",
            "--workspace",
            "workspace-1",
            "--ratio",
            "9:16",
            "--model-version",
            "seedance2.0fast",
            "--duration",
            "4",
            "--asset-id",
            assetId,
            "--image",
            "/resources/u/image.png",
            "--video",
            "/resources/u/video.mp4",
            "--audio",
            "/resources/u/audio.mp3",
            "--prompt",
            "Start @视频1 then @图片1 with @音频1",
            "--submit",
            "1",
            "--retry",
            "2"),
        argv.getAllValues().get(0));
    List<String> expectedStatus =
        List.of(
            "jimeng-agent",
            "status",
            "--workspace",
            "workspace-1",
            "--search-key",
            assetId,
            "--download",
            "1",
            "--type",
            "video",
            "--limit",
            "1",
            "--max-pages",
            "5");
    assertEquals(expectedStatus, argv.getAllValues().get(1));
    assertEquals(expectedStatus, argv.getAllValues().get(2));
    argv.getAllValues().forEach(OpenCliCanvasFunctionAdaptersTest::assertNoHubManagedArguments);
    assertEquals(List.of(5L, 5L), sleeps);
    assertArrayEquals(new byte[] {4, 5, 6}, context.materialized);
  }

  @Test
  void seedancePreflightRejectsBadFormatDurationTotalsAndUnknownSubmittingOutcome() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
    CanvasFunctionDefinition def = adapter.functions().get(0);
    CanvasFunctionFrozenReference badCodec =
        reference(10L, 0, 100L, CanvasResourceKind.VIDEO, "bad.webp", "video/webp", 2000L);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            adapter.preflight(
                run(
                    def,
                    "x",
                    Map.of("ratio", "16:9", "duration", 5),
                    List.of(badCodec),
                    "QUEUED",
                    Map.of())));

    List<CanvasFunctionFrozenReference> tooLong =
        List.of(
            reference(10L, 0, 100L, CanvasResourceKind.VIDEO, "a.mp4", "video/mp4", 8000L),
            reference(11L, 0, 101L, CanvasResourceKind.VIDEO, "b.mov", "video/quicktime", 8000L));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            adapter.preflight(
                run(
                    def,
                    "x",
                    Map.of("ratio", "16:9", "duration", 5),
                    tooLong,
                    "QUEUED",
                    Map.of())));

    CanvasFunctionFrozenRun unknown =
        run(
            def,
            "x",
            Map.of("ratio", "16:9", "duration", 5),
            List.of(),
            "SEEDANCE_SUBMITTING",
            Map.of());
    assertThrows(
        CanvasFunctionUnknownException.class,
        () -> adapter.execute(new RecordingContext(Map.of()), unknown));
    verify(client, never()).execute(any(), anyLong());

    List<CanvasFunctionFrozenReference> tooManyImages = new ArrayList<>();
    for (int index = 0; index < 13; index++) {
      tooManyImages.add(image(100L + index, 0, 200L + index, "image-" + index + ".png"));
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            adapter.preflight(
                run(
                    def,
                    "x",
                    Map.of("ratio", "16:9", "duration", 5),
                    tooManyImages,
                    "QUEUED",
                    Map.of())));
  }

  @Test
  void seedanceRecoveryPollsExistingExecutionWithoutResubmissionAndCancelUsesCurrentExecution() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    List<Long> sleeps = new ArrayList<>();
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, sleeps::add);
    ExecutionResource output =
        new ExecutionResource("video.mp4", "video/mp4", 1L, null, "/api/resources/video.mp4");
    when(client.getExecution("status-existing", 0))
        .thenReturn(
            new Execution(
                "status-existing",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"ready\",\"downloaded\":true}]",
                "",
                List.of(output),
                true));
    when(client.openResource(output))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {9}), 1L, "video/mp4"));
    Map<String, Object> state = new LinkedHashMap<>();
    state.put("uploads", List.of());
    state.put("assetId", "0123456789abcdef");
    state.put("executionId", "status-existing");
    state.put("pollStartedAt", Instant.now().toString());
    CanvasFunctionFrozenRun run =
        run(
            adapter.functions().get(0),
            "x",
            Map.of("ratio", "16:9", "duration", 5),
            List.of(),
            "SEEDANCE_STATUS_POLLING",
            state);

    assertEquals(List.of(TARGET), adapter.execute(new RecordingContext(Map.of()), run));
    assertTrue(sleeps.isEmpty());
    verify(client, never()).execute(any(), anyLong());
    adapter.cancel(run);
    verify(client).cancelPendingBestEffort("status-existing");
  }

  @Test
  void seedanceFailedAndCancelledAssetStatusesAreTerminalErrors() {
    for (String assetStatus : List.of("failed", "cancelled")) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
      String executionId = "status-" + assetStatus;
      when(client.getExecution(executionId, 0))
          .thenReturn(
              new Execution(
                  executionId,
                  ExecutionStatus.SUCCEEDED,
                  "[{\"status\":\"" + assetStatus + "\",\"downloaded\":false}]",
                  "",
                  List.of(),
                  true));
      Map<String, Object> state = new LinkedHashMap<>();
      state.put("uploads", List.of());
      state.put("assetId", "0123456789abcdef");
      state.put("executionId", executionId);
      state.put("pollStartedAt", Instant.now().toString());
      CanvasFunctionFrozenRun run =
          run(
              adapter.functions().get(0),
              "x",
              Map.of("ratio", "16:9", "duration", 5),
              List.of(),
              "SEEDANCE_STATUS_POLLING",
              state);

      OpenCliHubException error =
          assertThrows(
              OpenCliHubException.class,
              () -> adapter.execute(new RecordingContext(Map.of()), run));
      assertTrue(error.getMessage().contains(assetStatus));
    }
  }

  @Test
  void seedanceDoesNotStartStatusExecutionWhenRunStopsDuringPollSleep() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    RecordingContext context = new RecordingContext(Map.of());
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> context.stop());
    Map<String, Object> state = new LinkedHashMap<>();
    state.put("uploads", List.of());
    state.put("assetId", "0123456789abcdef");
    state.put("pollStartedAt", Instant.now().toString());
    CanvasFunctionFrozenRun run =
        run(
            adapter.functions().get(0),
            "x",
            Map.of("ratio", "16:9", "duration", 5),
            List.of(),
            "SEEDANCE_STATUS_WAITING",
            state);

    assertThrows(IllegalStateException.class, () -> adapter.execute(context, run));
    verify(client, never()).execute(any(), anyLong());
  }

  @Test
  void gptRecoveryPollsToSuccessAndAllNonSuccessTerminalStatusesFailWithoutResubmission() {
    for (ExecutionStatus status :
        List.of(ExecutionStatus.FAILED, ExecutionStatus.TIMED_OUT, ExecutionStatus.CANCELLED)) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
      when(client.getExecution("existing", 0))
          .thenReturn(new Execution("existing", status, "", "", List.of(), true));
      CanvasFunctionFrozenRun run =
          run(
              adapter.functions().get(0),
              "draw",
              Map.of("ratio", "auto"),
              List.of(),
              "GPT_IMAGE_POLLING",
              Map.of("executionId", "existing", "uploads", List.of()));

      OpenCliHubException error =
          assertThrows(
              OpenCliHubException.class,
              () -> adapter.execute(new RecordingContext(Map.of()), run));
      assertTrue(error.getMessage().contains(status.name()));
      verify(client, never()).execute(any(), anyLong());
    }

    OpenCliHubClient client = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
    ExecutionResource output =
        new ExecutionResource("x.png", "image/png", 1L, null, "/api/resources/x.png");
    when(client.getExecution(anyString(), anyInt()))
        .thenAnswer(
            invocation ->
                invocation.<Integer>getArgument(1) == 0
                    ? new Execution("existing", ExecutionStatus.RUNNING, "", "", List.of(), true)
                    : new Execution(
                        "existing", ExecutionStatus.SUCCEEDED, "", "", List.of(output), true));
    when(client.openResource(output))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {1}), 1L, "image/png"));
    CanvasFunctionFrozenRun run =
        run(
            adapter.functions().get(0),
            "draw",
            Map.of("ratio", "auto"),
            List.of(),
            "GPT_IMAGE_POLLING",
            Map.of("executionId", "existing", "uploads", List.of()));

    assertEquals(List.of(TARGET), adapter.execute(new RecordingContext(Map.of()), run));
    verify(client).getExecution("existing", 120);

    CanvasFunctionFrozenRun noExecution =
        run(
            adapter.functions().get(0),
            "draw",
            Map.of("ratio", "auto"),
            List.of(),
            "QUEUED",
            Map.of());
    adapter.cancel(noExecution);
    verify(client, never()).cancelPendingBestEffort(anyString());
  }

  @Test
  void seedanceSubmissionRecoveryUsesNotFoundAsRetryThenMaterializesReadyVideo() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
    when(client.execute(any(), anyLong()))
        .thenReturn(
            new Execution("status-1", ExecutionStatus.PENDING, "", "", List.of(), true),
            new Execution("status-2", ExecutionStatus.PENDING, "", "", List.of(), true));
    when(client.getExecution("status-1", 0))
        .thenReturn(
            new Execution(
                "status-1",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"not_found\"}]",
                "",
                List.of(),
                true));
    ExecutionResource output =
        new ExecutionResource("video.mp4", "video/mp4", 1L, null, "/api/resources/video.mp4");
    when(client.getExecution("status-2", 0))
        .thenReturn(
            new Execution(
                "status-2",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"ready\",\"downloaded\":true}]",
                "",
                List.of(output),
                true));
    when(client.openResource(output))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {8}), 1L, "video/mp4"));
    CanvasFunctionFrozenRun run =
        run(
            adapter.functions().get(0),
            "x",
            Map.of("ratio", "16:9", "duration", 5),
            List.of(),
            "SEEDANCE_STATUS_WAITING",
            Map.of(
                "assetId",
                "0123456789abcdef",
                "pollStartedAt",
                Instant.now().toString(),
                "uploads",
                List.of()));
    RecordingContext context = new RecordingContext(Map.of());

    assertEquals(List.of(TARGET), adapter.execute(context, run));
    verify(client, times(2)).execute(any(), anyLong());
    assertTrue(context.stages.contains("SEEDANCE_STATUS_WAITING"));
    assertEquals("SEEDANCE_MATERIALIZING", context.stages.get(context.stages.size() - 1));
  }

  @Test
  void seedanceRejectsMalformedSubmissionAndStatusShapesAndHubTerminalFailures() {
    // 提交结果无法确认 submitted 时保持 UNKNOWN，绝不误重提扣费。
    for (String ambiguousStdout :
        List.of(
            "[]",
            "[{},{}]",
            "{}",
            "not-json",
            "[{\"submitted\":false}]",
            "[{\"status\":\"prepared\",\"submitted\":false}]",
            "[{\"submitted\":\"true\"}]",
            "[{\"status\":\"submitted\",\"submitted\":false}]")) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
      when(client.execute(any(), anyLong()))
          .thenReturn(
              new Execution("submit-exec", ExecutionStatus.PENDING, "", "", List.of(), true));
      when(client.getExecution("submit-exec", 0))
          .thenReturn(
              new Execution(
                  "submit-exec", ExecutionStatus.SUCCEEDED, ambiguousStdout, "", List.of(), true));
      CanvasFunctionFrozenRun run =
          run(
              adapter.functions().get(0),
              "x",
              Map.of("ratio", "16:9", "duration", 5),
              List.of(),
              "QUEUED",
              Map.of());
      assertThrows(
          CanvasFunctionUnknownException.class,
          () -> adapter.submit(new RecordingContext(Map.of()), run));
    }

    // 提交轮询期间网络异常或 Hub 已开始执行后的终态失败，一律进入 UNKNOWN。
    for (Execution terminalOrNull :
        new Execution[] {
          null,
          new Execution("submit-exec", ExecutionStatus.TIMED_OUT, "", "", List.of(), true),
          new Execution("submit-exec", ExecutionStatus.CANCELLED, "", "", List.of(), true),
          new Execution(
              "submit-exec",
              ExecutionStatus.SUCCEEDED,
              "[{\"submitted\":true}]",
              "",
              List.of(),
              false),
          new Execution("submit-exec", ExecutionStatus.FAILED, "", "", List.of(), true)
        }) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
      when(client.execute(any(), anyLong()))
          .thenReturn(
              new Execution("submit-exec", ExecutionStatus.PENDING, "", "", List.of(), true));
      if (terminalOrNull == null) {
        when(client.getExecution("submit-exec", 0))
            .thenThrow(new OpenCliHubException("Hub poll network failure https://s3cr3t@hub/x"));
      } else {
        when(client.getExecution("submit-exec", 0)).thenReturn(terminalOrNull);
      }
      CanvasFunctionFrozenRun run =
          run(
              adapter.functions().get(0),
              "x",
              Map.of("ratio", "16:9", "duration", 5),
              List.of(),
              "QUEUED",
              Map.of());
      CanvasFunctionUnknownException unknown =
          assertThrows(
              CanvasFunctionUnknownException.class,
              () -> adapter.submit(new RecordingContext(Map.of()), run));
      assertFalse(unknown.getMessage().contains("s3cr3t"));
      assertNull(unknown.getCause());
    }

    for (String stdout :
        List.of(
            "[]",
            "[{\"status\":\"ready\"},{\"status\":\"ready\"}]",
            "{}",
            "[{\"status\":\"ready\",\"downloaded\":false}]",
            "[{\"status\":\"ready\",\"downloaded\":true}]",
            "[{\"status\":\"some-unknown\"}]")) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
      when(client.getExecution("status-existing", 0))
          .thenReturn(
              new Execution(
                  "status-existing", ExecutionStatus.SUCCEEDED, stdout, "", List.of(), true));
      RecordingContext context = new RecordingContext(Map.of());
      assertThrows(
          CanvasFunctionUnknownException.class,
          () ->
              adapter.execute(
                  context,
                  seedanceStatusRun(adapter, "status-existing", Instant.now().toString())));
      assertEquals("0123456789abcdef", context.lastAdapterState.get(OpenCliAdapterState.ASSET_ID));
      assertFalse(context.lastAdapterState.containsKey(OpenCliAdapterState.EXECUTION_ID));
    }

    for (ExecutionStatus status :
        List.of(ExecutionStatus.FAILED, ExecutionStatus.TIMED_OUT, ExecutionStatus.CANCELLED)) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
      when(client.getExecution("status-existing", 0))
          .thenReturn(new Execution("status-existing", status, "", "", List.of(), true));
      RecordingContext context = new RecordingContext(Map.of());
      assertThrows(
          CanvasFunctionUnknownException.class,
          () ->
              adapter.execute(
                  context,
                  seedanceStatusRun(adapter, "status-existing", Instant.now().toString())));
      assertEquals("0123456789abcdef", context.lastAdapterState.get(OpenCliAdapterState.ASSET_ID));
      assertFalse(context.lastAdapterState.containsKey(OpenCliAdapterState.EXECUTION_ID));
    }
  }

  /** Hub 在开始执行前进入终态证明 CLI 从未运行，即外部任务未创建。 */
  @Test
  void seedanceNeverStartedTerminalSubmissionIsNotSubmitted() {
    for (ExecutionStatus status :
        List.of(ExecutionStatus.FAILED, ExecutionStatus.TIMED_OUT, ExecutionStatus.CANCELLED)) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
      when(client.execute(any(), anyLong()))
          .thenReturn(
              new Execution("queue-full", ExecutionStatus.PENDING, "", "", List.of(), false));
      when(client.getExecution("queue-full", 0))
          .thenReturn(new Execution("queue-full", status, "", "", List.of(), false));
      RecordingContext context = new RecordingContext(Map.of());

      CanvasFunctionNotSubmittedException error =
          assertThrows(
              CanvasFunctionNotSubmittedException.class,
              () ->
                  adapter.submit(
                      context,
                      run(
                          adapter.functions().get(0),
                          "x",
                          Map.of("ratio", "16:9", "duration", 5),
                          List.of(),
                          "QUEUED",
                          Map.of())));

      assertEquals("Seedance generation was not created: HUB_NEVER_STARTED", error.getMessage());
      assertNull(error.getCause());
    }
  }

  /** 状态查询结束但结果不可信时，恢复启动新窗口，重新查询原资产且只发送 status。 */
  @ParameterizedTest
  @ValueSource(strings = {"terminal", "over-budget", "stdout", "download", "materialize"})
  void seedanceResumesOriginalAssetAfterUnresolvedTerminalQuery(String failurePoint) {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    Instant started = Instant.parse("2026-01-01T00:00:00Z");
    Clock clock = mock(Clock.class);
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, clock, ignored -> {});
    ExecutionResource output =
        new ExecutionResource("video.mp4", "video/mp4", 1L, null, "/api/resources/video.mp4");
    String ready = "[{\"status\":\"ready\",\"downloaded\":true}]";
    String privateDetail = "provider-secret-marker";
    ExecutionStatus status =
        "terminal".equals(failurePoint) ? ExecutionStatus.TIMED_OUT : ExecutionStatus.SUCCEEDED;
    AtomicReference<Instant> now = new AtomicReference<>(started);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    when(client.getExecution("status-old", 0))
        .thenAnswer(
            ignored -> {
              if ("over-budget".equals(failurePoint)) {
                now.set(started.plusSeconds(601));
              }
              return new Execution(
                  "status-old",
                  status,
                  "stdout".equals(failurePoint) ? privateDetail : ready,
                  privateDetail,
                  List.of(output),
                  true);
            });
    RecordingContext first = spy(new RecordingContext(Map.of()));
    if ("download".equals(failurePoint)) {
      when(client.openResource(output)).thenThrow(new OpenCliHubException(privateDetail));
    } else if ("materialize".equals(failurePoint)) {
      when(client.openResource(output))
          .thenReturn(
              new HubResourceStream(new ByteArrayInputStream(new byte[] {1}), 1L, "video/mp4"));
      doThrow(new IllegalStateException(privateDetail)).when(first).materializeOutput(any(), any());
    }

    CanvasFunctionUnknownException error =
        assertThrows(
            CanvasFunctionUnknownException.class,
            () ->
                adapter.execute(
                    first, seedanceStatusRun(adapter, "status-old", started.toString())));
    assertFalse(error.getMessage().contains(privateDetail));
    assertNull(error.getCause());
    assertEquals("0123456789abcdef", first.lastAdapterState.get(OpenCliAdapterState.ASSET_ID));
    assertFalse(first.lastAdapterState.containsKey(OpenCliAdapterState.EXECUTION_ID));

    Instant resumedAt = started.plusSeconds(7200);
    now.set(resumedAt);
    doReturn(new HubResourceStream(new ByteArrayInputStream(new byte[] {2}), 1L, "video/mp4"))
        .when(client)
        .openResource(output);
    when(client.execute(any(), anyLong()))
        .thenReturn(new Execution("status-new", ExecutionStatus.PENDING, "", "", List.of(), true));
    when(client.getExecution("status-new", 0))
        .thenReturn(
            new Execution(
                "status-new", ExecutionStatus.SUCCEEDED, ready, "", List.of(output), true));
    CanvasFunctionFrozenRun resumed =
        run(
            adapter.functions().get(0),
            "x",
            Map.of(),
            List.of(image(10L, 0, 100L, "ref.png")),
            "SUBMITTED",
            first.lastAdapterState);
    RecordingContext second = new RecordingContext(Map.of());
    assertEquals(List.of(TARGET), adapter.execute(second, resumed));
    assertArrayEquals(new byte[] {2}, second.materialized);
    assertEquals(
        resumedAt.toString(), second.lastAdapterState.get(OpenCliAdapterState.POLL_STARTED_AT));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<String>> argv = ArgumentCaptor.forClass(List.class);
    verify(client).execute(argv.capture(), anyLong());
    assertEquals(List.of("jimeng-agent", "status"), argv.getValue().subList(0, 2));
    assertEquals(
        "0123456789abcdef", argv.getValue().get(argv.getValue().indexOf("--search-key") + 1));
    verify(client).getExecution("status-old", 0);
    verify(client, never()).upload(anyString(), anyString(), anyLong(), any());
  }

  /** POST 失联无 ID；GET 失联保留此前 checkpoint 的查询 ID。 */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void seedanceKeepsOnlyKnownQueryIdWhenHubDoesNotReportTerminal(boolean startedQuery) {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    Instant now = Instant.parse("2026-01-01T00:00:00Z");
    SeedanceCanvasFunctionAdapter adapter =
        seedanceAdapter(client, Clock.fixed(now, ZoneOffset.UTC), ignored -> {});
    OpenCliHubException failure = new OpenCliHubException("provider-secret-marker");
    if (startedQuery) {
      when(client.execute(any(), anyLong()))
          .thenReturn(new Execution("pending", ExecutionStatus.PENDING, "", "", List.of(), true));
      when(client.getExecution("pending", 0)).thenThrow(failure);
    } else {
      when(client.execute(any(), anyLong())).thenThrow(failure);
    }
    CanvasFunctionFrozenRun initial = seedanceStatusRun(adapter, null, now.toString());
    RecordingContext context = new RecordingContext(Map.of());
    CanvasFunctionUnknownException error =
        assertThrows(CanvasFunctionUnknownException.class, () -> adapter.execute(context, initial));
    assertFalse(error.getMessage().contains(failure.getMessage()));
    assertNull(error.getCause());
    if (startedQuery) {
      assertEquals("pending", context.lastAdapterState.get(OpenCliAdapterState.EXECUTION_ID));
      assertEquals("0123456789abcdef", context.lastAdapterState.get(OpenCliAdapterState.ASSET_ID));
      // 人工 RESUME 复用尚未确认终态的查询，而不是另开一个查询。
      CanvasFunctionFrozenRun resumed =
          run(
              adapter.functions().get(0),
              "x",
              Map.of(),
              List.of(),
              "SUBMITTED",
              context.lastAdapterState);
      assertThrows(CanvasFunctionUnknownException.class, () -> adapter.execute(context, resumed));
      verify(client, times(2)).getExecution("pending", 0);
    } else {
      assertTrue(context.stages.isEmpty());
    }
    verify(client).execute(any(), anyLong());
  }

  /** 查询超过单次预算时保留未终结 ID；普通重领取不能重置总预算。 */
  @Test
  void seedanceQueryTimeoutAndExpiredReclaimRetainAssetAndPendingQuery() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    Instant started = Instant.parse("2026-01-01T00:00:00Z");
    AtomicReference<Instant> now = new AtomicReference<>(started);
    Clock clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, clock, ignored -> {});
    when(client.execute(any(), anyLong()))
        .thenAnswer(
            invocation -> {
              now.set(started.plusMillis(invocation.<Long>getArgument(1)));
              return new Execution("pending", ExecutionStatus.RUNNING, "", "", List.of(), true);
            });
    RecordingContext context = new RecordingContext(Map.of());
    assertThrows(
        CanvasFunctionUnknownException.class,
        () -> adapter.execute(context, seedanceStatusRun(adapter, null, started.toString())));
    assertEquals("pending", context.lastAdapterState.get(OpenCliAdapterState.EXECUTION_ID));
    assertEquals(
        started.toString(), context.lastAdapterState.get(OpenCliAdapterState.POLL_STARTED_AT));
    now.set(started.plusSeconds(7200));
    assertThrows(
        CanvasFunctionUnknownException.class,
        () -> adapter.execute(context, seedanceStatusRun(adapter, "pending", started.toString())));
    assertEquals(List.of("SEEDANCE_STATUS_POLLING"), context.stages);
    verify(client).execute(any(), anyLong());
    verifyNoMoreInteractions(client);
  }

  /** 物化遇到租约 CAS 取消时，不以 UNKNOWN 替换原异常。 */
  @Test
  void seedancePreservesMaterializationCancellationAfterLeaseLoss() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
    ExecutionResource output =
        new ExecutionResource("video.mp4", "video/mp4", 1L, null, "/api/resources/video.mp4");
    when(client.getExecution("status-existing", 0))
        .thenReturn(
            new Execution(
                "status-existing",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"ready\",\"downloaded\":true}]",
                "",
                List.of(output),
                true));
    when(client.openResource(output))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {1}), 1L, "video/mp4"));
    RecordingContext context = spy(new RecordingContext(Map.of()));
    RuntimeException cancellation = new RuntimeException("simulated CAS cancellation");
    doAnswer(
            invocation -> {
              context.stop();
              throw cancellation;
            })
        .when(context)
        .materializeOutput(any(), any());
    assertSame(
        cancellation,
        assertThrows(
            RuntimeException.class,
            () ->
                adapter.execute(
                    context,
                    seedanceStatusRun(adapter, "status-existing", Instant.now().toString()))));
  }

  @Test
  void seedanceCheckpointDeadlineAndInterruptedSleepFailBeforeAnyStatusSubmission() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
    assertThrows(
        CanvasFunctionUnknownException.class,
        () ->
            adapter.execute(
                new RecordingContext(Map.of()), seedanceStatusRun(adapter, null, null)));
    assertThrows(
        CanvasFunctionUnknownException.class,
        () ->
            adapter.execute(
                new RecordingContext(Map.of()),
                seedanceStatusRun(adapter, null, "not-an-instant")));

    SeedanceCanvasFunctionAdapter interrupted =
        seedanceAdapter(
            client,
            ignored -> {
              throw new InterruptedException("stop");
            });
    assertThrows(
        CanvasFunctionUnknownException.class,
        () ->
            interrupted.execute(
                new RecordingContext(Map.of()),
                seedanceStatusRun(interrupted, null, Instant.now().toString())));
    assertTrue(Thread.currentThread().isInterrupted());
    Thread.interrupted();
    verify(client, never()).execute(any(), anyLong());
  }

  @Test
  void adapterPreflightRejectsUnsupportedKindsMetadataAndCheckpointUploadMismatch() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter gpt = gptAdapter(client);
    CanvasFunctionFrozenReference video =
        reference(10L, 0, 100L, CanvasResourceKind.VIDEO, "video.mp4", "video/mp4", 2000L);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            gpt.preflight(
                run(
                    gpt.functions().get(0),
                    "x",
                    Map.of("ratio", "auto"),
                    List.of(video),
                    "QUEUED",
                    Map.of())));

    SeedanceCanvasFunctionAdapter seedance = seedanceAdapter(client, ignored -> {});
    CanvasFunctionFrozenReference text =
        reference(11L, 0, 101L, CanvasResourceKind.TEXT, "text.txt", "text/plain", null);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            seedance.preflight(
                run(
                    seedance.functions().get(0),
                    "x",
                    Map.of("ratio", "16:9", "duration", 5),
                    List.of(text),
                    "QUEUED",
                    Map.of())));
    CanvasFunctionFrozenReference malformedAudio =
        reference(12L, 0, 102L, CanvasResourceKind.AUDIO, "audio.wav", "audio/wav", null);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            seedance.preflight(
                run(
                    seedance.functions().get(0),
                    "x",
                    Map.of("ratio", "16:9", "duration", 5),
                    List.of(malformedAudio),
                    "QUEUED",
                    Map.of())));

    Map<String, Object> mismatched = new LinkedHashMap<>();
    mismatched.put("executionId", "existing");
    mismatched.put(
        "uploads",
        List.of(
            Map.of(
                "resourceId", new UUID(0L, 999L).toString(), "resourcePath", "/resources/a.png")));
    CanvasFunctionFrozenRun recovery =
        run(
            gpt.functions().get(0),
            "x",
            Map.of("ratio", "auto"),
            List.of(image(10L, 0, 100L, "a.png")),
            "GPT_IMAGE_POLLING",
            mismatched);
    assertThrows(
        IllegalArgumentException.class,
        () -> gpt.execute(new RecordingContext(Map.of()), recovery));
    verify(client, never()).getExecution(anyString(), anyInt());
  }

  @Test
  void adaptersWrapMaterializedHubResourceCloseFailures() {
    InputStream closeFailure =
        new ByteArrayInputStream(new byte[] {1}) {
          @Override
          public void close() throws IOException {
            throw new IOException("close failed");
          }
        };
    OpenCliHubClient gptClient = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter gpt = gptAdapter(gptClient);
    ExecutionResource imageOutput =
        new ExecutionResource("x.png", "image/png", 1L, null, "/api/resources/x.png");
    when(gptClient.getExecution("gpt-existing", 0))
        .thenReturn(
            new Execution(
                "gpt-existing", ExecutionStatus.SUCCEEDED, "", "", List.of(imageOutput), true));
    when(gptClient.openResource(imageOutput))
        .thenReturn(new HubResourceStream(closeFailure, 1L, "image/png"));
    CanvasFunctionFrozenRun gptRun =
        run(
            gpt.functions().get(0),
            "x",
            Map.of("ratio", "auto"),
            List.of(),
            "GPT_IMAGE_POLLING",
            Map.of("executionId", "gpt-existing", "uploads", List.of()));
    assertThrows(
        UncheckedIOException.class, () -> gpt.execute(new RecordingContext(Map.of()), gptRun));

    InputStream videoCloseFailure =
        new ByteArrayInputStream(new byte[] {1}) {
          @Override
          public void close() throws IOException {
            throw new IOException("close failed");
          }
        };
    OpenCliHubClient seedanceClient = mock(OpenCliHubClient.class);
    SeedanceCanvasFunctionAdapter seedance = seedanceAdapter(seedanceClient, ignored -> {});
    ExecutionResource videoOutput =
        new ExecutionResource("x.mp4", "video/mp4", 1L, null, "/api/resources/x.mp4");
    when(seedanceClient.getExecution("seedance-existing", 0))
        .thenReturn(
            new Execution(
                "seedance-existing",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"ready\",\"downloaded\":true}]",
                "",
                List.of(videoOutput),
                true));
    when(seedanceClient.openResource(videoOutput))
        .thenReturn(new HubResourceStream(videoCloseFailure, 1L, "video/mp4"));
    assertThrows(
        CanvasFunctionUnknownException.class,
        () ->
            seedance.execute(
                new RecordingContext(Map.of()),
                seedanceStatusRun(seedance, "seedance-existing", Instant.now().toString())));
  }

  /** 目录外的 Seedance 函数名必须在 preflight 失败，绝不猜测参数。 */
  @Test
  void seedancePreflightRejectsUnsupportedFunctionName() {
    SeedanceCanvasFunctionAdapter adapter =
        seedanceAdapter(mock(OpenCliHubClient.class), ignored -> {});

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                adapter.preflight(
                    run(
                        renamed(adapter.functions().get(0), "unsupported-seedance"),
                        "a prompt",
                        Map.of(),
                        List.of(),
                        "INITIAL",
                        Map.of())));

    assertTrue(error.getMessage().contains("unsupported Seedance function"));
  }

  /** 空白提示词在 preflight 就被拒绝，绝不带着空白提交。 */
  @Test
  void seedancePreflightRejectsBlankPrompt() {
    SeedanceCanvasFunctionAdapter adapter =
        seedanceAdapter(mock(OpenCliHubClient.class), ignored -> {});

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                adapter.preflight(
                    run(
                        adapter.functions().get(0),
                        "   ",
                        Map.of("ratio", "16:9"),
                        List.of(),
                        "INITIAL",
                        Map.of())));

    assertTrue(error.getMessage().contains("Seedance prompt must not be blank"));
  }

  /** 引用清单约束：图片 MIME、音频容器、视频时长与引用数量上限都由 preflight 逐一拒绝。 */
  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidSeedanceManifests")
  void seedancePreflightRejectsInvalidReferences(
      String scenario, List<CanvasFunctionFrozenReference> manifest, String expectedMessage) {
    SeedanceCanvasFunctionAdapter adapter =
        seedanceAdapter(mock(OpenCliHubClient.class), ignored -> {});

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                adapter.preflight(
                    run(
                        adapter.functions().get(0),
                        "valid prompt",
                        Map.of("ratio", "16:9"),
                        manifest,
                        "INITIAL",
                        Map.of())));

    assertTrue(error.getMessage().contains(expectedMessage), scenario + ": " + error.getMessage());
  }

  private static Stream<Arguments> invalidSeedanceManifests() {
    return Stream.of(
        Arguments.of(
            "image reference with a non-image MIME type",
            List.of(
                reference(
                    1L, 0, 100L, CanvasResourceKind.IMAGE, "file.pdf", "application/pdf", null)),
            "Seedance IMAGE reference must use image/* MIME"),
        Arguments.of(
            "audio reference with an unsupported container",
            List.of(
                reference(1L, 0, 101L, CanvasResourceKind.AUDIO, "audio.ogg", "audio/ogg", 5000L)),
            "Seedance AUDIO requires audio/wav or audio/mpeg"),
        Arguments.of(
            "video shorter than two seconds",
            List.of(
                reference(1L, 0, 102L, CanvasResourceKind.VIDEO, "short.mp4", "video/mp4", 1000L)),
            "VIDEO duration must be between 2 and 15 seconds"),
        Arguments.of(
            "more than three videos",
            List.of(
                reference(1L, 0, 100L, CanvasResourceKind.VIDEO, "v1.mp4", "video/mp4", 2500L),
                reference(1L, 1, 101L, CanvasResourceKind.VIDEO, "v2.mp4", "video/mp4", 2500L),
                reference(1L, 2, 102L, CanvasResourceKind.VIDEO, "v3.mp4", "video/mp4", 2500L),
                reference(1L, 3, 103L, CanvasResourceKind.VIDEO, "v4.mp4", "video/mp4", 2500L)),
            "Seedance accepts at most 3 VIDEO and 3 AUDIO references"));
  }

  /** 当前 jimeng-agent CLI：连字符参数、提交前写入资产编号，按结果行 submitted 确认提交。 */
  @Test
  void seedanceRealCliSubmitUsesHyphenArgsCheckpointedAssetIdAndResultRow() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
    ExecutionResource output =
        new ExecutionResource("video.mp4", "video/mp4", 1L, null, "/api/resources/video.mp4");
    when(client.execute(any(), anyLong()))
        .thenReturn(
            new Execution("submit-exec", ExecutionStatus.PENDING, "", "", List.of(), true),
            new Execution("status-exec", ExecutionStatus.PENDING, "", "", List.of(), true));
    when(client.getExecution("submit-exec", 0))
        .thenReturn(
            new Execution(
                "submit-exec",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"submitted\",\"submitted\":true}]",
                "",
                List.of(),
                true));
    when(client.getExecution("status-exec", 0))
        .thenReturn(
            new Execution(
                "status-exec",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"ready\",\"downloaded\":true}]",
                "",
                List.of(output),
                true));
    when(client.openResource(output))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {7}), 1L, "video/mp4"));
    RecordingContext context = new RecordingContext(Map.of());
    CanvasFunctionFrozenRun run =
        run(
            adapter.functions().get(1),
            "draw",
            Map.of("ratio", "9:16", "duration", 4),
            List.of(),
            "QUEUED",
            Map.of());

    adapter.submit(context, run);

    Map<String, Object> submittedState = context.lastAdapterState;
    String assetId = (String) submittedState.get(OpenCliAdapterState.ASSET_ID);
    assertTrue(assetId.matches("[0-9a-f]{16}"), assetId);
    assertFalse(submittedState.containsKey(OpenCliAdapterState.EXECUTION_ID));
    assertNotNull(submittedState.get(OpenCliAdapterState.POLL_STARTED_AT));
    int submitting = context.stages.indexOf("SEEDANCE_SUBMITTING");
    assertTrue(submitting > 0);
    assertEquals(
        assetId, context.checkpointStates.get(submitting).get(OpenCliAdapterState.ASSET_ID));
    assertTrue(context.stages.indexOf("SEEDANCE_SUBMISSION_POLLING") > submitting);

    CanvasFunctionFrozenRun submittedRun =
        new CanvasFunctionFrozenRun(
            CANVAS,
            SPACE,
            NODE,
            "output",
            REQUEST,
            binding(adapter.functions().get(1)),
            run.args(),
            run.manifest(),
            run.outputs(),
            CanvasFunctionSubmitState.SUBMITTED,
            "SEEDANCE_STATUS_WAITING",
            submittedState);
    assertEquals(List.of(TARGET), adapter.execute(context, submittedRun));

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<String>> argv = ArgumentCaptor.forClass(List.class);
    verify(client, times(2)).execute(argv.capture(), anyLong());
    assertEquals(
        List.of(
            "jimeng-agent",
            "video",
            "--workspace",
            "workspace-1",
            "--ratio",
            "9:16",
            "--model-version",
            "seedance2.0fast",
            "--duration",
            "4",
            "--asset-id",
            assetId,
            "--prompt",
            "draw",
            "--submit",
            "1",
            "--retry",
            "2"),
        argv.getAllValues().get(0));
    assertEquals(
        List.of(
            "jimeng-agent",
            "status",
            "--workspace",
            "workspace-1",
            "--search-key",
            assetId,
            "--download",
            "1",
            "--type",
            "video",
            "--limit",
            "1",
            "--max-pages",
            "5"),
        argv.getAllValues().get(1));
    validateRealCliArgv(argv.getAllValues().get(0));
    validateRealCliArgv(argv.getAllValues().get(1));
  }

  /** 真实 OpenCLI commands.json：拒绝旧下划线参数，且适配器读取的结果列必须在命令列中声明。 */
  @Test
  void realOpenCliCommandsCatalogRejectsLegacyUnderscoreOptionsAndDeclaresReadColumns() {
    assertTrue(realCliColumns("jimeng-agent/status").containsAll(List.of("status", "downloaded")));
    assertTrue(realCliColumns("jimeng-agent/video").contains("submitted"));

    validateRealCliArgv(
        List.of(
            "jimeng-agent",
            "status",
            "--workspace",
            "workspace-1",
            "--search-key",
            "0123456789abcdef",
            "--download",
            "1",
            "--type",
            "video",
            "--limit",
            "1",
            "--max-pages",
            "5"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            validateRealCliArgv(
                List.of(
                    "jimeng-agent",
                    "status",
                    "--workspace",
                    "workspace-1",
                    "--search_key",
                    "0123456789abcdef")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            validateRealCliArgv(
                List.of(
                    "jimeng-agent",
                    "status",
                    "--workspace",
                    "workspace-1",
                    "--search-key",
                    "0123456789abcdef",
                    "--max_pages",
                    "5")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            validateRealCliArgv(
                List.of(
                    "jimeng-agent",
                    "video",
                    "--workspace",
                    "workspace-1",
                    "--ratio",
                    "16:9",
                    "--model_version",
                    "seedance2.0fast",
                    "--submit",
                    "1")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            validateRealCliArgv(
                List.of(
                    "jimeng-agent",
                    "video",
                    "--workspace",
                    "workspace-1",
                    "--ratio",
                    "16:9",
                    "--submit",
                    "1")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            validateRealCliArgv(
                List.of(
                    "jimeng-agent",
                    "status",
                    "--workspace",
                    "workspace-1",
                    "--search-key",
                    "0123456789abcdef",
                    "--download",
                    "2")));
  }

  /** 失败信封前缀区分可证明未创建与不确定；公开原因固定文案加错误码，不带远端正文。 */
  @Test
  void seedanceFailureEnvelopePrefixesDecideNotCreatedOrUnknown() {
    for (String prefix :
        List.of(
            "JIMENG_PREPARE_FAILED",
            "JIMENG_SUBMIT_FAILED",
            "JIMENG_SUBMIT_REJECTED",
            "JIMENG_SUBMIT_UNCONFIRMED")) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
      when(client.execute(any(), anyLong()))
          .thenReturn(
              new Execution("submit-exec", ExecutionStatus.PENDING, "", "", List.of(), true));
      when(client.getExecution("submit-exec", 0))
          .thenReturn(
              new Execution(
                  "submit-exec",
                  ExecutionStatus.FAILED,
                  "{\"ok\":false,\"error\":{\"code\":\"COMMAND_EXEC\",\"message\":\""
                      + prefix
                      + ": private-detail\",\"exitCode\":1}}",
                  "private-stderr",
                  List.of(),
                  true));
      RecordingContext context = new RecordingContext(Map.of());
      CanvasFunctionFrozenRun run =
          run(
              adapter.functions().get(0),
              "x",
              Map.of("ratio", "16:9", "duration", 5),
              List.of(),
              "QUEUED",
              Map.of());
      if ("JIMENG_SUBMIT_UNCONFIRMED".equals(prefix)) {
        CanvasFunctionUnknownException unknown =
            assertThrows(CanvasFunctionUnknownException.class, () -> adapter.submit(context, run));
        assertTrue(unknown.getMessage().contains("outcome unknown"));
        assertFalse(unknown.getMessage().contains("private-detail"));
        assertNull(unknown.getCause());
      } else {
        CanvasFunctionNotSubmittedException notSubmitted =
            assertThrows(
                CanvasFunctionNotSubmittedException.class, () -> adapter.submit(context, run));
        assertEquals("Seedance generation was not created: " + prefix, notSubmitted.getMessage());
        assertFalse(notSubmitted.getMessage().contains("private-detail"));
        assertNull(notSubmitted.getCause());
      }
    }
  }

  /** 卡片待确认积分时立即给出需要人工确认的固定原因，并保留资产编号供恢复。 */
  @Test
  void seedanceCardPendingRequiresManualCreditConfirmation() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
    when(client.getExecution("status-existing", 0))
        .thenReturn(
            new Execution(
                "status-existing",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"card_pending\",\"downloaded\":false}]",
                "",
                List.of(),
                true));
    RecordingContext context = new RecordingContext(Map.of());

    CanvasFunctionUnknownException error =
        assertThrows(
            CanvasFunctionUnknownException.class,
            () ->
                adapter.execute(
                    context,
                    seedanceStatusRun(adapter, "status-existing", Instant.now().toString())));

    assertEquals(
        "Seedance generation is waiting for credit confirmation in Jimeng; confirm the credits in Jimeng and resume this run",
        error.getMessage());
    assertEquals("0123456789abcdef", context.lastAdapterState.get(OpenCliAdapterState.ASSET_ID));
    assertFalse(context.lastAdapterState.containsKey(OpenCliAdapterState.EXECUTION_ID));
    verify(client, never()).execute(any(), anyLong());
  }

  /** unknown 与 not_found 均继续轮询，拿到 ready 后物化。 */
  @Test
  void seedanceUnknownAndNotFoundStatusesKeepPollingThenMaterialize() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    List<Long> sleeps = new ArrayList<>();
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, sleeps::add);
    ExecutionResource output =
        new ExecutionResource("video.mp4", "video/mp4", 1L, null, "/api/resources/video.mp4");
    when(client.execute(any(), anyLong()))
        .thenReturn(
            new Execution("status-1", ExecutionStatus.PENDING, "", "", List.of(), true),
            new Execution("status-2", ExecutionStatus.PENDING, "", "", List.of(), true),
            new Execution("status-3", ExecutionStatus.PENDING, "", "", List.of(), true));
    when(client.getExecution("status-1", 0))
        .thenReturn(
            new Execution(
                "status-1",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"unknown\"}]",
                "",
                List.of(),
                true));
    when(client.getExecution("status-2", 0))
        .thenReturn(
            new Execution(
                "status-2",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"not_found\"}]",
                "",
                List.of(),
                true));
    when(client.getExecution("status-3", 0))
        .thenReturn(
            new Execution(
                "status-3",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"ready\",\"downloaded\":true}]",
                "",
                List.of(output),
                true));
    when(client.openResource(output))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {5}), 1L, "video/mp4"));
    CanvasFunctionFrozenRun run =
        run(
            adapter.functions().get(0),
            "x",
            Map.of("ratio", "16:9", "duration", 5),
            List.of(),
            "SEEDANCE_STATUS_WAITING",
            Map.of(
                "assetId",
                "0123456789abcdef",
                "pollStartedAt",
                Instant.now().toString(),
                "uploads",
                List.of()));
    RecordingContext context = new RecordingContext(Map.of());

    assertEquals(List.of(TARGET), adapter.execute(context, run));

    verify(client, times(3)).execute(any(), anyLong());
    assertEquals(List.of(5L, 5L, 5L), sleeps);
    assertArrayEquals(new byte[] {5}, context.materialized);
  }

  /** maxCredits 仅显式配置时传 --max-credits；未配置时绝不自动确认积分。 */
  @Test
  void seedanceMaxCreditsIsForwardedOnlyWhenConfigured() {
    for (boolean configured : List.of(false, true)) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      String configuredField = configured ? ",\"maxCredits\":12" : "";
      OpenCliSettings settings =
          OpenCliTestSettings.parse(
              "{\"enabled\":true,\"baseUrl\":\"http://hub.local\","
                  + "\"seedance\":{\"enabled\":true,\"workspaceId\":\"workspace-1\","
                  + "\"retry\":2,\"statusPollIntervalMillis\":5"
                  + configuredField
                  + "}}");
      SeedanceCanvasFunctionAdapter adapter =
          new SeedanceCanvasFunctionAdapter(settings, client, MAPPER, ignored -> {});
      when(client.execute(any(), anyLong()))
          .thenReturn(
              new Execution("submit-exec", ExecutionStatus.PENDING, "", "", List.of(), true));
      when(client.getExecution("submit-exec", 0))
          .thenReturn(
              new Execution(
                  "submit-exec",
                  ExecutionStatus.SUCCEEDED,
                  "[{\"status\":\"submitted\",\"submitted\":true}]",
                  "",
                  List.of(),
                  true));
      adapter.submit(
          new RecordingContext(Map.of()),
          run(
              adapter.functions().get(0),
              "x",
              Map.of("ratio", "16:9", "duration", 5),
              List.of(),
              "QUEUED",
              Map.of()));

      @SuppressWarnings("unchecked")
      ArgumentCaptor<List<String>> argv = ArgumentCaptor.forClass(List.class);
      verify(client).execute(argv.capture(), anyLong());
      List<String> tokens = argv.getValue();
      if (configured) {
        assertEquals("12", tokens.get(tokens.indexOf("--max-credits") + 1));
      } else {
        assertFalse(tokens.contains("--max-credits"));
      }
    }
  }

  /** 提交回执丢失后仍可按已持久化的资产编号查询；未确认提交的旧 executionId 先查是否未创建再按资产查询。 */
  @Test
  void seedanceResumeQueriesAssetIdAndInspectsUnconfirmedSubmission() {
    ExecutionResource output =
        new ExecutionResource("video.mp4", "video/mp4", 1L, null, "/api/resources/video.mp4");

    // 提交请求结果丢失（无 executionId）但资产编号已写入 checkpoint：恢复直接按资产编号查。
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
    when(client.execute(any(), anyLong()))
        .thenReturn(new Execution("status-lost", ExecutionStatus.PENDING, "", "", List.of(), true));
    when(client.getExecution("status-lost", 0))
        .thenReturn(
            new Execution(
                "status-lost",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"ready\",\"downloaded\":true}]",
                "",
                List.of(output),
                true));
    when(client.openResource(output))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {1}), 1L, "video/mp4"));
    RecordingContext lostContext = new RecordingContext(Map.of());
    assertEquals(
        List.of(TARGET),
        adapter.execute(
            lostContext,
            run(
                adapter.functions().get(0),
                "prompt",
                Map.of("ratio", "16:9"),
                List.of(),
                "SUBMITTED",
                Map.of(OpenCliAdapterState.ASSET_ID, "0123456789abcdef", "uploads", List.of()))));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<String>> lostArgv = ArgumentCaptor.forClass(List.class);
    verify(client).execute(lostArgv.capture(), anyLong());
    assertEquals(List.of("jimeng-agent", "status"), lostArgv.getValue().subList(0, 2));
    assertEquals(
        "0123456789abcdef",
        lostArgv.getValue().get(lostArgv.getValue().indexOf("--search-key") + 1));
    verify(client, never()).upload(anyString(), anyString(), anyLong(), any(InputStream.class));

    // 人工 RESUME 未确认提交：原提交已开始但结果不明，随后按资产编号查询并找回视频。
    OpenCliHubClient ambiguousClient = mock(OpenCliHubClient.class);
    SeedanceCanvasFunctionAdapter ambiguousAdapter =
        seedanceAdapter(ambiguousClient, ignored -> {});
    when(ambiguousClient.getExecution("submit-ambiguous", 0))
        .thenReturn(
            new Execution("submit-ambiguous", ExecutionStatus.FAILED, "", "", List.of(), true));
    when(ambiguousClient.execute(any(), anyLong()))
        .thenReturn(
            new Execution("status-after", ExecutionStatus.PENDING, "", "", List.of(), true));
    when(ambiguousClient.getExecution("status-after", 0))
        .thenReturn(
            new Execution(
                "status-after",
                ExecutionStatus.SUCCEEDED,
                "[{\"status\":\"ready\",\"downloaded\":true}]",
                "",
                List.of(output),
                true));
    when(ambiguousClient.openResource(output))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {2}), 1L, "video/mp4"));
    RecordingContext ambiguousContext = new RecordingContext(Map.of());
    assertEquals(
        List.of(TARGET),
        ambiguousAdapter.execute(
            ambiguousContext,
            run(
                ambiguousAdapter.functions().get(0),
                "prompt",
                Map.of("ratio", "16:9"),
                List.of(),
                "SUBMITTED",
                Map.of(
                    OpenCliAdapterState.ASSET_ID,
                    "0123456789abcdef",
                    OpenCliAdapterState.EXECUTION_ID,
                    "submit-ambiguous",
                    "uploads",
                    List.of()))));
    verify(ambiguousClient).getExecution("submit-ambiguous", 0);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<String>> recoveredArgv = ArgumentCaptor.forClass(List.class);
    verify(ambiguousClient).execute(recoveredArgv.capture(), anyLong());
    assertEquals(
        "0123456789abcdef",
        recoveredArgv.getValue().get(recoveredArgv.getValue().indexOf("--search-key") + 1));
    assertEquals(
        "0123456789abcdef", ambiguousContext.lastAdapterState.get(OpenCliAdapterState.ASSET_ID));
    assertFalse(ambiguousContext.lastAdapterState.containsKey(OpenCliAdapterState.EXECUTION_ID));

    // 原提交在开始前已终态：直接判定未创建，不发新查询。
    for (Execution original :
        List.of(
            new Execution("submit-never", ExecutionStatus.FAILED, "", "", List.of(), false),
            new Execution(
                "submit-never",
                ExecutionStatus.FAILED,
                "{\"ok\":false,\"error\":{\"code\":\"COMMAND_EXEC\",\"message\":\"JIMENG_SUBMIT_REJECTED: private-detail\",\"exitCode\":1}}",
                "",
                List.of(),
                true))) {
      String expectedCode = original.started() ? "JIMENG_SUBMIT_REJECTED" : "HUB_NEVER_STARTED";
      OpenCliHubClient stoppedClient = mock(OpenCliHubClient.class);
      SeedanceCanvasFunctionAdapter stoppedAdapter = seedanceAdapter(stoppedClient, ignored -> {});
      when(stoppedClient.getExecution("submit-never", 0)).thenReturn(original);
      CanvasFunctionNotSubmittedException error =
          assertThrows(
              CanvasFunctionNotSubmittedException.class,
              () ->
                  stoppedAdapter.execute(
                      new RecordingContext(Map.of()),
                      run(
                          stoppedAdapter.functions().get(0),
                          "prompt",
                          Map.of("ratio", "16:9"),
                          List.of(),
                          "SUBMITTED",
                          Map.of(
                              OpenCliAdapterState.ASSET_ID,
                              "0123456789abcdef",
                              OpenCliAdapterState.EXECUTION_ID,
                              "submit-never",
                              "uploads",
                              List.of()))));
      assertEquals("Seedance generation was not created: " + expectedCode, error.getMessage());
      assertFalse(error.getMessage().contains("private-detail"));
      verify(stoppedClient, never()).execute(any(), anyLong());
    }
  }

  /** 运行已停止时提交轮询必须立刻失败，不再消耗远端查询。 */
  @Test
  void seedanceSubmissionPollingFailsWhenTheRunIsNoLongerRunning() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
    when(client.execute(any(), anyLong()))
        .thenReturn(
            new Execution("submit-stopped", ExecutionStatus.PENDING, "", "", List.of(), true));
    RecordingContext context = new RecordingContext(Map.of());
    when(client.getExecution("submit-stopped", 0))
        .thenAnswer(
            invocation -> {
              context.stop();
              return new Execution(
                  "submit-stopped", ExecutionStatus.RUNNING, "", "", List.of(), true);
            });

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () ->
                adapter.submit(
                    context,
                    run(
                        adapter.functions().get(0),
                        "prompt",
                        Map.of("ratio", "16:9"),
                        List.of(),
                        "QUEUED",
                        Map.of())));

    assertTrue(error.getMessage().contains("run is no longer running"));
    verify(client, times(1)).getExecution("submit-stopped", 0);
  }

  /** 提交前的本地准备失败证明未创建外部任务，公开固定原因且不猜测字符串。 */
  @Test
  void seedanceSubmitFailsClosedWhenAnArgumentHasTheWrongType() {
    SeedanceCanvasFunctionAdapter adapter =
        seedanceAdapter(mock(OpenCliHubClient.class), ignored -> {});

    CanvasFunctionNotSubmittedException error =
        assertThrows(
            CanvasFunctionNotSubmittedException.class,
            () ->
                adapter.submit(
                    new RecordingContext(Map.of()),
                    run(
                        adapter.functions().get(0),
                        "prompt",
                        Map.of("ratio", 16),
                        List.of(),
                        "INITIAL",
                        Map.of())));

    assertEquals("Seedance generation was not created: PREPARATION_FAILED", error.getMessage());
    assertNull(error.getCause());
  }

  /** 提交请求的失败分类：凭据/关闭/401/4xx/未连接可证明未创建，其余保持 UNKNOWN；两个适配器一致。 */
  @Test
  void openCliSubmitFailureKindsMapToNotSubmittedOrUnknownForBothAdapters() {
    record Case(OpenCliHubException.Kind kind, boolean notCreated, String product) {}
    for (String product : List.of("Seedance", "GPT Image")) {
      for (OpenCliHubException.Kind kind :
          List.of(
              OpenCliHubException.Kind.CREDENTIAL_UNAVAILABLE,
              OpenCliHubException.Kind.DISABLED,
              OpenCliHubException.Kind.AUTH_REJECTED,
              OpenCliHubException.Kind.HTTP_CLIENT_ERROR,
              OpenCliHubException.Kind.TRANSPORT,
              OpenCliHubException.Kind.HTTP_STATUS,
              OpenCliHubException.Kind.PROTOCOL,
              OpenCliHubException.Kind.DESTINATION_REJECTED,
              OpenCliHubException.Kind.INDETERMINATE)) {
        Case testCase =
            new Case(
                kind,
                switch (kind) {
                  case CREDENTIAL_UNAVAILABLE,
                      DISABLED,
                      AUTH_REJECTED,
                      HTTP_CLIENT_ERROR,
                      TRANSPORT -> true;
                  case HTTP_STATUS, PROTOCOL, DESTINATION_REJECTED, INDETERMINATE -> false;
                },
                product);
        OpenCliHubClient client = mock(OpenCliHubClient.class);
        when(client.execute(any(), anyLong()))
            .thenThrow(
                new OpenCliHubException(
                    testCase.kind(), "OpenCLI Hub request failed: sensitive-remote-detail"));
        RecordingContext context = new RecordingContext(Map.of());
        if ("Seedance".equals(product)) {
          SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
          CanvasFunctionFrozenRun run =
              run(
                  adapter.functions().get(0),
                  "prompt",
                  Map.of("ratio", "16:9"),
                  List.of(),
                  "QUEUED",
                  Map.of());
          if (testCase.notCreated()) {
            CanvasFunctionNotSubmittedException error =
                assertThrows(
                    CanvasFunctionNotSubmittedException.class, () -> adapter.submit(context, run));
            assertEquals(
                "Seedance generation was not created: " + testCase.kind().name(),
                error.getMessage());
            assertFalse(error.getMessage().contains("sensitive-remote-detail"));
            assertNull(error.getCause());
          } else {
            CanvasFunctionUnknownException error =
                assertThrows(
                    CanvasFunctionUnknownException.class, () -> adapter.submit(context, run));
            assertTrue(error.getMessage().contains("outcome unknown"));
            assertFalse(error.getMessage().contains("sensitive-remote-detail"));
            assertNull(error.getCause());
          }
        } else {
          GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
          CanvasFunctionFrozenRun run =
              run(
                  adapter.functions().get(0),
                  "prompt",
                  Map.of("ratio", "auto"),
                  List.of(),
                  "QUEUED",
                  Map.of());
          if (testCase.notCreated()) {
            CanvasFunctionNotSubmittedException error =
                assertThrows(
                    CanvasFunctionNotSubmittedException.class, () -> adapter.submit(context, run));
            assertEquals(
                "GPT Image generation was not created: " + testCase.kind().name(),
                error.getMessage());
            assertFalse(error.getMessage().contains("sensitive-remote-detail"));
            assertNull(error.getCause());
          } else {
            CanvasFunctionUnknownException error =
                assertThrows(
                    CanvasFunctionUnknownException.class, () -> adapter.submit(context, run));
            assertTrue(error.getMessage().contains("outcome unknown"));
            assertFalse(error.getMessage().contains("sensitive-remote-detail"));
            assertNull(error.getCause());
          }
        }
      }
    }
  }

  /** 提交前的上传或参数组装失败可证明未创建；Run 已停止时原异常不被改写。 */
  @Test
  void openCliPreparationFailuresAreNotSubmittedAndStoppedRunIsPreserved() {
    String marker = "sensitive-upload-detail";
    for (boolean seedance : List.of(true, false)) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      when(client.upload(anyString(), anyString(), anyLong(), any(InputStream.class)))
          .thenThrow(new OpenCliHubException(OpenCliHubException.Kind.HTTP_CLIENT_ERROR, marker));
      if (seedance) {
        SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
        CanvasFunctionNotSubmittedException error =
            assertThrows(
                CanvasFunctionNotSubmittedException.class,
                () ->
                    adapter.submit(
                        new RecordingContext(Map.of(RESOURCE_100, bytes(1))),
                        run(
                            adapter.functions().get(0),
                            "prompt",
                            Map.of("ratio", "16:9"),
                            List.of(image(10L, 0, 100L, "a.png")),
                            "QUEUED",
                            Map.of())));
        assertEquals("Seedance generation was not created: PREPARATION_FAILED", error.getMessage());
        assertFalse(error.getMessage().contains(marker));
      } else {
        GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
        CanvasFunctionNotSubmittedException error =
            assertThrows(
                CanvasFunctionNotSubmittedException.class,
                () ->
                    adapter.submit(
                        new RecordingContext(Map.of(RESOURCE_100, bytes(1))),
                        run(
                            adapter.functions().get(0),
                            "prompt",
                            Map.of("ratio", "auto"),
                            List.of(image(10L, 0, 100L, "a.png")),
                            "QUEUED",
                            Map.of())));
        assertEquals(
            "GPT Image generation was not created: PREPARATION_FAILED", error.getMessage());
        assertFalse(error.getMessage().contains(marker));
      }
      verify(client, never()).execute(any(), anyLong());
    }

    // Run 已停止（内部取消/失去所有权）时上传失败原样抛出，不改成 NotSubmitted。
    for (boolean seedance : List.of(true, false)) {
      OpenCliHubClient client = mock(OpenCliHubClient.class);
      RecordingContext context = new RecordingContext(Map.of(RESOURCE_100, bytes(1)));
      RuntimeException stopped =
          new IllegalStateException("Canvas Function run is no longer running");
      when(client.upload(anyString(), anyString(), anyLong(), any(InputStream.class)))
          .thenAnswer(
              invocation -> {
                context.stop();
                throw stopped;
              });
      if (seedance) {
        SeedanceCanvasFunctionAdapter adapter = seedanceAdapter(client, ignored -> {});
        assertSame(
            stopped,
            assertThrows(
                RuntimeException.class,
                () ->
                    adapter.submit(
                        context,
                        run(
                            adapter.functions().get(0),
                            "prompt",
                            Map.of("ratio", "16:9"),
                            List.of(image(10L, 0, 100L, "a.png")),
                            "QUEUED",
                            Map.of()))));
      } else {
        GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
        assertSame(
            stopped,
            assertThrows(
                RuntimeException.class,
                () ->
                    adapter.submit(
                        context,
                        run(
                            adapter.functions().get(0),
                            "prompt",
                            Map.of("ratio", "auto"),
                            List.of(image(10L, 0, 100L, "a.png")),
                            "QUEUED",
                            Map.of()))));
      }
    }
  }

  /** 目录外的 GPT Image 函数名必须在 preflight 失败，绝不猜测参数。 */
  @Test
  void gptImagePreflightRejectsUnsupportedFunctionName() {
    GptImage2CanvasFunctionAdapter adapter = gptAdapter(mock(OpenCliHubClient.class));

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                adapter.preflight(
                    run(
                        renamed(adapter.functions().get(0), "unsupported-gpt"),
                        "a prompt",
                        Map.of(),
                        List.of(),
                        "INITIAL",
                        Map.of())));

    assertTrue(error.getMessage().contains("unsupported GPT Image function"));
  }

  /** 空白提示词在 preflight 就被拒绝，绝不带着空白提交。 */
  @Test
  void gptImagePreflightRejectsBlankPrompt() {
    GptImage2CanvasFunctionAdapter adapter = gptAdapter(mock(OpenCliHubClient.class));

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                adapter.preflight(
                    run(
                        adapter.functions().get(0),
                        "   ",
                        Map.of(),
                        List.of(),
                        "INITIAL",
                        Map.of())));

    assertTrue(error.getMessage().contains("GPT Image prompt must not be blank"));
  }

  /** 轮询 RUNNING 到 SUCCEEDED，并把唯一的图片产物交给画布。 */
  @Test
  void gptImageExecutePollsTheRunningExecutionAndMaterializesTheImage() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
    when(client.getExecution("exec-polling", 0))
        .thenReturn(
            new Execution("exec-polling", ExecutionStatus.RUNNING, "", "", List.of(), true));
    ExecutionResource imageResource =
        new ExecutionResource("res.png", "image/png", 100L, null, "/api/resources/res.png");
    when(client.getExecution("exec-polling", 120))
        .thenReturn(
            new Execution(
                "exec-polling", ExecutionStatus.SUCCEEDED, "", "", List.of(imageResource), true));
    when(client.openResource(imageResource))
        .thenReturn(
            new HubResourceStream(new ByteArrayInputStream(new byte[] {1, 2, 3}), 3L, "image/png"));

    RecordingContext context = new RecordingContext(Map.of());
    List<UUID> result =
        adapter.execute(
            context,
            run(
                adapter.functions().get(0),
                "prompt",
                Map.of(),
                List.of(),
                "GPT_IMAGE_POLLING",
                Map.of(OpenCliAdapterState.EXECUTION_ID, "exec-polling", "uploads", List.of())));

    assertEquals(1, result.size());
  }

  /** 运行已停止时轮询必须失败，不再等待下一次查询。 */
  @Test
  void gptImageExecuteFailsWhenTheRunIsNoLongerRunning() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    GptImage2CanvasFunctionAdapter adapter = gptAdapter(client);
    when(client.getExecution("exec-stopped", 0))
        .thenReturn(
            new Execution("exec-stopped", ExecutionStatus.RUNNING, "", "", List.of(), true));
    RecordingContext context = new RecordingContext(Map.of());
    context.stop();

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () ->
                adapter.execute(
                    context,
                    run(
                        adapter.functions().get(0),
                        "prompt",
                        Map.of(),
                        List.of(),
                        "GPT_IMAGE_POLLING",
                        Map.of(
                            OpenCliAdapterState.EXECUTION_ID,
                            "exec-stopped",
                            "uploads",
                            List.of()))));

    assertTrue(error.getMessage().contains("run is no longer running"));
  }

  /** 提交前的本地准备失败证明未创建外部任务，公开固定原因且不猜测字符串。 */
  @Test
  void gptImageSubmitFailsClosedWhenAnArgumentHasTheWrongType() {
    GptImage2CanvasFunctionAdapter adapter = gptAdapter(mock(OpenCliHubClient.class));

    CanvasFunctionNotSubmittedException error =
        assertThrows(
            CanvasFunctionNotSubmittedException.class,
            () ->
                adapter.submit(
                    new RecordingContext(Map.of()),
                    run(
                        adapter.functions().get(0),
                        "prompt",
                        Map.of("ratio", 16),
                        List.of(),
                        "INITIAL",
                        Map.of())));

    assertEquals("GPT Image generation was not created: PREPARATION_FAILED", error.getMessage());
    assertNull(error.getCause());
  }

  /** 同名适配器恢复或取消旧引用时，来源缺失或不匹配都不访问 Hub。 */
  @Test
  void rejectsLegacyAndForeignHubCheckpointsBeforeAnyRequest() {
    OpenCliHubClient client = mock(OpenCliHubClient.class);
    for (var adapter : List.of(gptAdapter(client), seedanceAdapter(client, ignored -> {}))) {
      var checkpoint =
          run(
              adapter.functions().getFirst(),
              "prompt",
              Map.of(),
              List.of(),
              "POLLING",
              Map.of("executionId", "old-execution"));
      for (Map<String, Object> state :
          List.of(
              Map.<String, Object>of("executionId", "old-execution"),
              Map.<String, Object>of(
                  "executionId", "old-execution", "hubOrigin", "https://old-hub.invalid/"))) {
        var submitted =
            new CanvasFunctionFrozenRun(
                checkpoint.canvasId(),
                checkpoint.spaceId(),
                checkpoint.nodeId(),
                checkpoint.nodeName(),
                checkpoint.requestId(),
                checkpoint.binding(),
                checkpoint.args(),
                checkpoint.manifest(),
                checkpoint.outputs(),
                CanvasFunctionSubmitState.SUBMITTED,
                checkpoint.stage(),
                state);
        var context = new RecordingContext(Map.of());
        assertThrows(
            CanvasFunctionUnknownException.class, () -> adapter.execute(context, submitted));
        assertThrows(
            CanvasFunctionUnknownException.class, () -> adapter.submit(context, submitted));
        adapter.cancel(submitted);
        assertTrue(context.stages.isEmpty());
      }
    }
    verifyNoInteractions(client);
  }

  /** 同一份定义换名：断言适配器只接受目录内的函数名。 */
  private static CanvasFunctionDefinition renamed(
      CanvasFunctionDefinition definition, String name) {
    return new CanvasFunctionDefinition(
        name,
        definition.description(),
        definition.argsSchema(),
        definition.outputs(),
        definition.referencePolicy());
  }

  private static CanvasFunctionFrozenRun seedanceStatusRun(
      SeedanceCanvasFunctionAdapter adapter, String executionId, String pollStartedAt) {
    Map<String, Object> state = new LinkedHashMap<>();
    state.put("uploads", List.of());
    state.put("assetId", "0123456789abcdef");
    if (executionId != null) {
      state.put("executionId", executionId);
    }
    if (pollStartedAt != null) {
      state.put("pollStartedAt", pollStartedAt);
    }
    return run(
        adapter.functions().get(0),
        "x",
        Map.of("ratio", "16:9", "duration", 5),
        List.of(),
        executionId == null ? "SEEDANCE_STATUS_WAITING" : "SEEDANCE_STATUS_POLLING",
        state);
  }

  private static JsonNode loadRealCliCommands() {
    try (InputStream input =
        OpenCliCanvasFunctionAdaptersTest.class.getResourceAsStream("commands.json")) {
      if (input == null) {
        throw new IllegalStateException("missing real OpenCLI commands.json test resource");
      }
      return MAPPER.readTree(input);
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }

  /** 以 Hub 同等规则校验 caller argv：声明、连字符、必填、类型与枚举均来自真实 commands.json。 */
  private static void validateRealCliArgv(List<String> argv) {
    if (argv == null || argv.size() < 2) {
      throw new IllegalArgumentException("argv must start with <site> <command>");
    }
    String site = argv.get(0);
    String name = argv.get(1);
    if (site == null || site.isBlank() || name == null || name.isBlank()) {
      throw new IllegalArgumentException("argv site and command must not be blank");
    }
    JsonNode command = REAL_CLI_COMMANDS.get(site + "/" + name);
    if (command == null || !command.isObject()) {
      throw new IllegalArgumentException("Unknown OpenCLI command: " + site + "/" + name);
    }
    List<JsonNode> positionals = new ArrayList<>();
    Map<String, JsonNode> named = new LinkedHashMap<>();
    for (JsonNode arg : command.path("args")) {
      String argName = arg.path("name").textValue();
      if (arg.path("positional").booleanValue()) {
        positionals.add(arg);
      } else {
        named.put(argName, arg);
      }
    }
    Map<String, Boolean> seen = new LinkedHashMap<>();
    int positionalCursor = 0;
    int cursor = 2;
    while (cursor < argv.size()) {
      String token = argv.get(cursor);
      if (token == null || token.isBlank()) {
        throw new IllegalArgumentException("Empty token at position " + cursor);
      }
      int equals = token.indexOf('=');
      String optionToken = equals > 0 ? token.substring(0, equals) : token;
      if (REAL_CLI_RESERVED_OPTIONS.contains(optionToken)) {
        throw new IllegalArgumentException("Hub-owned option must not be supplied: " + optionToken);
      }
      if (!token.startsWith("-")) {
        if (positionalCursor >= positionals.size()) {
          throw new IllegalArgumentException("Unexpected positional argument: " + token);
        }
        JsonNode arg = positionals.get(positionalCursor++);
        validateRealCliValue(arg, token);
        seen.put(arg.path("name").textValue(), true);
        cursor += 1;
        continue;
      }
      if (optionToken.length() == 2 && optionToken.startsWith("-")) {
        throw new IllegalArgumentException("Hub-owned short option must not be supplied: " + token);
      }
      if (!optionToken.startsWith("--")) {
        throw new IllegalArgumentException("Unknown OpenCLI option: " + optionToken);
      }
      String optionName = optionToken.substring(2);
      JsonNode arg = named.get(optionName);
      if (arg == null) {
        throw new IllegalArgumentException("Unknown OpenCLI option: " + optionToken);
      }
      String type = arg.path("type").textValue();
      boolean booleanFlag =
          !arg.path("valueRequired").booleanValue()
              && !arg.path("required").booleanValue()
              && ("boolean".equalsIgnoreCase(type) || "bool".equalsIgnoreCase(type));
      if (booleanFlag) {
        if (equals > 0) {
          throw new IllegalArgumentException(
              "Boolean flag must not carry an inline value: " + optionToken);
        }
        seen.put(optionName, true);
        cursor += 1;
        continue;
      }
      String value;
      if (equals > 0) {
        value = token.substring(equals + 1);
        cursor += 1;
      } else {
        if (cursor + 1 >= argv.size()) {
          throw new IllegalArgumentException("OpenCLI option requires a value: " + optionToken);
        }
        value = argv.get(cursor + 1);
        if (value == null) {
          throw new IllegalArgumentException(
              "OpenCLI option value must not be null: " + optionToken);
        }
        cursor += 2;
      }
      validateRealCliValue(arg, value);
      seen.put(optionName, true);
    }
    for (JsonNode arg : command.path("args")) {
      String argName = arg.path("name").textValue();
      if (arg.path("required").booleanValue() && !seen.containsKey(argName)) {
        throw new IllegalArgumentException("Missing required OpenCLI argument: " + argName);
      }
    }
  }

  private static void validateRealCliValue(JsonNode arg, String value) {
    String name = arg.path("name").textValue();
    String type = arg.path("type").textValue();
    if ("int".equalsIgnoreCase(type) || "integer".equalsIgnoreCase(type)) {
      try {
        Long.parseLong(value.trim());
      } catch (NumberFormatException error) {
        throw new IllegalArgumentException(
            "OpenCLI option --" + name + " expects int but got: " + value);
      }
    } else if ("float".equalsIgnoreCase(type)
        || "double".equalsIgnoreCase(type)
        || "number".equalsIgnoreCase(type)) {
      try {
        Double.parseDouble(value.trim());
      } catch (NumberFormatException error) {
        throw new IllegalArgumentException(
            "OpenCLI option --" + name + " expects number but got: " + value);
      }
    } else if ("boolean".equalsIgnoreCase(type) || "bool".equalsIgnoreCase(type)) {
      if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
        throw new IllegalArgumentException(
            "OpenCLI option --" + name + " expects boolean but got: " + value);
      }
    }
    JsonNode choices = arg.path("choices");
    if (choices.isArray() && !choices.isEmpty()) {
      List<String> allowed = new ArrayList<>();
      for (JsonNode choice : choices) {
        allowed.add(
            choice.isNumber()
                ? choice.decimalValue().stripTrailingZeros().toPlainString()
                : choice.asString());
      }
      if (!allowed.contains(value)) {
        throw new IllegalArgumentException(
            "OpenCLI option --" + name + " value not in choices: " + value);
      }
    }
  }

  private static List<String> realCliColumns(String key) {
    JsonNode command = REAL_CLI_COMMANDS.get(key);
    if (command == null || !command.path("columns").isArray()) {
      throw new IllegalArgumentException("Unknown OpenCLI command columns: " + key);
    }
    List<String> columns = new ArrayList<>();
    for (JsonNode column : command.path("columns")) {
      columns.add(column.asString());
    }
    return List.copyOf(columns);
  }

  private static void assertNoHubManagedArguments(List<String> argv) {
    for (String token : List.of("--format", "-f", "--profile", "--op")) {
      assertFalse(argv.contains(token), () -> "Hub-managed argument must be absent: " + token);
    }
  }

  /** 已启用的 GPT Image：只显式给出本用例需要的业务开关，其余取真实 schema 默认值。 */
  private static GptImage2CanvasFunctionAdapter gptAdapter(OpenCliHubClient client) {
    return new GptImage2CanvasFunctionAdapter(
        OpenCliTestSettings.parse(
            "{\"enabled\":true,\"baseUrl\":\"http://hub.local\","
                + "\"gptImage2\":{\"paidEnabled\":true}}"),
        client);
  }

  /** 已启用的 Seedance：轮询间隔 5ms 让等待预算用例可断言，其余取真实 schema 默认值。 */
  private static SeedanceCanvasFunctionAdapter seedanceAdapter(
      OpenCliHubClient client, SeedanceCanvasFunctionAdapter.Sleeper sleeper) {
    return seedanceAdapter(client, Clock.systemUTC(), sleeper);
  }

  private static SeedanceCanvasFunctionAdapter seedanceAdapter(
      OpenCliHubClient client, Clock clock, SeedanceCanvasFunctionAdapter.Sleeper sleeper) {
    return new SeedanceCanvasFunctionAdapter(
        OpenCliTestSettings.parse(
            "{\"enabled\":true,\"baseUrl\":\"http://hub.local\","
                + "\"seedance\":{\"enabled\":true,\"workspaceId\":\"workspace-1\","
                + "\"retry\":2,\"statusPollIntervalMillis\":5}}"),
        client,
        MAPPER,
        clock,
        sleeper);
  }

  private static CanvasFunctionFrozenRun run(
      CanvasFunctionDefinition definition,
      String prompt,
      Map<String, Object> parameters,
      List<CanvasFunctionFrozenReference> manifest,
      String stage,
      Map<String, Object> state) {
    Map<String, CanvasJson> argsMap = new LinkedHashMap<>();
    if (prompt != null) {
      argsMap.put("prompt", new JsonText(prompt));
    }
    if (parameters != null) {
      for (Map.Entry<String, Object> entry : parameters.entrySet()) {
        if (entry.getValue() instanceof String s) {
          argsMap.put(entry.getKey(), new JsonText(s));
        } else if (entry.getValue() instanceof Number n) {
          argsMap.put(entry.getKey(), new JsonNumber(new BigDecimal(n.toString())));
        } else if (entry.getValue() instanceof Boolean b) {
          argsMap.put(entry.getKey(), new JsonBool(b));
        }
      }
    }
    CanvasFunctionOutputSpec spec = definition.outputs().get(0);
    String outputName = spec.resolveName("output");
    List<CanvasFunctionFrozenOutput> outputs =
        List.of(new CanvasFunctionFrozenOutput(TARGET, 0, spec.kind(), outputName));
    Map<String, Object> checkpoint = new LinkedHashMap<>(state);
    if (!checkpoint.isEmpty()) {
      checkpoint.putIfAbsent(OpenCliAdapterState.HUB_ORIGIN, "http://hub.local/");
    }
    return new CanvasFunctionFrozenRun(
        CANVAS,
        SPACE,
        NODE,
        "output",
        REQUEST,
        binding(definition),
        new JsonObject(argsMap),
        manifest,
        outputs,
        state.isEmpty()
            ? CanvasFunctionSubmitState.SUBMITTING
            : CanvasFunctionSubmitState.SUBMITTED,
        stage,
        checkpoint);
  }

  private static CanvasFunctionFrozenReference image(
      long nodeId, int index, long resourceId, String name) {
    return reference(nodeId, index, resourceId, CanvasResourceKind.IMAGE, name, "image/png", null);
  }

  private static CanvasFunctionFrozenReference reference(
      long nodeId,
      int index,
      long resourceId,
      CanvasResourceKind kind,
      String name,
      String mediaType,
      Long durationMs) {
    UUID resource = new UUID(0L, resourceId);
    return new CanvasFunctionFrozenReference(
        new UUID(0L, nodeId),
        index,
        resource,
        resource,
        kind,
        name,
        mediaType,
        100L,
        kind == CanvasResourceKind.IMAGE ? 512L : 512L,
        kind == CanvasResourceKind.IMAGE ? 512L : 512L,
        durationMs);
  }

  private static byte[] bytes(int length) {
    return new byte[length];
  }

  private static final class RecordingContext implements CanvasFunctionExecutionContext {
    private final Map<UUID, byte[]> resources;
    private final List<String> stages = new ArrayList<>();
    private final List<Map<String, Object>> checkpointStates = new ArrayList<>();
    private final List<UUID> openedResourceIds = new ArrayList<>();
    private Map<String, Object> lastAdapterState = Map.of();
    private byte[] materialized;
    private boolean running = true;

    private RecordingContext(Map<UUID, byte[]> resources) {
      this.resources = resources;
    }

    void stop() {
      running = false;
    }

    @Override
    public void checkpoint(String stage, Map<String, Object> adapterState) {
      stages.add(stage);
      checkpointStates.add(Map.copyOf(adapterState));
      this.lastAdapterState = Map.copyOf(adapterState);
    }

    @Override
    public boolean isRunning() {
      return running;
    }

    @Override
    public CanvasFunctionResourceStream openOriginal(CanvasFunctionFrozenReference reference) {
      openedResourceIds.add(reference.resourceId());
      byte[] data = resources.get(reference.resourceId());
      if (data == null) {
        throw new IllegalArgumentException("unknown fixture resource: " + reference.resourceId());
      }
      return new CanvasFunctionResourceStream(
          new ByteArrayInputStream(data), (long) data.length, () -> {});
    }

    @Override
    public UUID materializeOutput(CanvasFunctionFrozenOutput output, InputStream content) {
      try {
        materialized = content.readAllBytes();
      } catch (IOException exception) {
        throw new UncheckedIOException(exception);
      }
      return output.resourceId();
    }

    @Override
    public UUID materializeTextOutput(CanvasFunctionFrozenOutput output, String text) {
      throw new UnsupportedOperationException();
    }
  }

  /** 内置函数绑定：目录 epoch 固定为 1，无插件来源。 */
  private static CanvasFunctionBinding binding(CanvasFunctionDefinition definition) {
    return new CanvasFunctionBinding(definition);
  }
}
