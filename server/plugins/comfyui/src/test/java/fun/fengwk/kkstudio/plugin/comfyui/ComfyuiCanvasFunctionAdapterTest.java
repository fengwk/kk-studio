package fun.fengwk.kkstudio.plugin.comfyui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionBinding;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFailedException;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenOutput;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenReference;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionResourceStream;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionUnknownException;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonNumber;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonObject;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonText;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptContent;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** H3 工作流的准备、提交、续做、取消与结果物化。 */
class ComfyuiCanvasFunctionAdapterTest {

  private static final UUID CANVAS = new UUID(0L, 7L);
  private static final UUID SPACE = new UUID(0L, 6L);
  private static final UUID NODE = new UUID(0L, 8L);
  private static final UUID REQUEST = new UUID(0L, 9L);
  private static final UUID TARGET = new UUID(0L, 99L);
  private static final UUID SOURCE_NODE = new UUID(0L, 2L);
  private static final UUID RESOURCE = new UUID(0L, 11L);
  private static final UUID SECOND_RESOURCE = new UUID(0L, 12L);
  private static final UUID THIRD_RESOURCE = new UUID(0L, 13L);
  private static final UUID THREAD_ID = new UUID(0L, 55L);
  private static final UUID SESSION_ID = new UUID(0L, 56L);
  private static final UUID UPLOAD_ID = new UUID(0L, 57L);
  private static final UUID BLOB_ID = new UUID(0L, 58L);
  private static final UUID CONFIGURED_PROMPT_AGENT_ID = new UUID(0L, 98L);

  private PluginPromptTasks promptTasks;
  private PluginPromptResources promptResources;

  private StandardComfyuiClient comfy;
  private ComfyuiCanvasFunctionAdapter adapter;

  @BeforeEach
  void setUp() {
    promptTasks = mock(PluginPromptTasks.class);
    promptResources = mock(PluginPromptResources.class);
    comfy = mock(StandardComfyuiClient.class);
    when(promptResources.stage(any(), any(), any(InputStream.class), anyLong()))
        .thenReturn(new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID));
    adapter = newAdapter(h3Settings(true, 1L, 1_000L));
  }

  private ComfyuiCanvasFunctionAdapter newAdapter(ComfyuiSettings settings) {
    return new ComfyuiCanvasFunctionAdapter(
        settings,
        settings.workflows().get(0),
        comfy,
        new H3MediaPreflight(),
        new H3PromptRequestBuilder(),
        promptTasks,
        promptResources);
  }

  /** 从插件默认配置派生配置修订：只有 schema 默认值与显式覆盖，H3 预置工作流保持不变。 */
  private static ComfyuiSettings h3Settings(
      boolean enabled, long pollIntervalMillis, long maxWaitMillis) {
    ObjectNode defaults =
        (ObjectNode) JsonValues.readTree(ComfyuiPlugin.CONFIGURATION_SCHEMA.defaultsJson());
    defaults.put("enabled", enabled);
    defaults.put("pollIntervalMillis", pollIntervalMillis);
    defaults.put("maxWaitMillis", maxWaitMillis);
    defaults.put("promptAgentId", CONFIGURED_PROMPT_AGENT_ID.toString());
    return ComfyuiSettings.parse(JsonValues.write(defaults));
  }

  /** 协议层只回传 entry.outputs；输出节点由冻结 selector 在定义侧解释。 */
  private static H3ComfyHistory historySuccess(String filename, String subfolder, String type) {
    ObjectNode outputs =
        (ObjectNode)
            JsonValues.readTree(
                "{\"92\":{\"videos\":[{\"filename\":\""
                    + filename
                    + "\",\"subfolder\":\""
                    + subfolder
                    + "\",\"type\":\""
                    + type
                    + "\"}]}}");
    return H3ComfyHistory.success(outputs);
  }

  @Test
  void executesAllStagesAndMaterializesOnlyTarget() {
    RecordingContext context = new RecordingContext();
    when(promptTasks.submit(any(), any(), anyString(), any())).thenReturn(THREAD_ID);
    when(promptTasks.await(any(), any(), any(), any())).thenReturn("enhanced prompt");
    when(comfy.upload(anyString(), anyString(), anyLong(), any(), any()))
        .thenReturn(new H3UploadedFile("11.png", "kk-studio/7", "input"));
    when(comfy.submit(any(), anyString())).thenReturn("p1");
    when(comfy.history("p1")).thenReturn(historySuccess("result.mp4", "video", "output"));
    when(comfy.download(any()))
        .thenReturn(
            new H3ComfyDownload(new ByteArrayInputStream(new byte[] {9, 8, 7}), 3L, "video/mp4"));

    Map<String, Object> submitted =
        adapter.prepare(context, run("QUEUED", Map.of())).orElseThrow().submit();
    assertEquals(List.of(TARGET), adapter.execute(context, run("SUBMITTED", submitted)));

    PluginPromptTaskOrigin origin = new PluginPromptTaskOrigin(NODE, REQUEST);
    verify(promptTasks).submit(eq(origin), eq(CONFIGURED_PROMPT_AGENT_ID), anyString(), any());
    verify(promptTasks).await(eq(origin), eq(THREAD_ID), any(), any());
    assertEquals(
        List.of(
            ComfyuiCanvasFunctionAdapter.INITIALIZED,
            ComfyuiCanvasFunctionAdapter.PROMPT_SUBMITTING,
            ComfyuiCanvasFunctionAdapter.PROMPT_WAITING,
            ComfyuiCanvasFunctionAdapter.PROMPT_READY,
            ComfyuiCanvasFunctionAdapter.COMFY_UPLOADING,
            ComfyuiCanvasFunctionAdapter.COMFY_UPLOADING,
            ComfyuiCanvasFunctionAdapter.COMFY_READY,
            ComfyuiCanvasFunctionAdapter.COMPLETE),
        context.stages);
    assertEquals(TARGET, context.materializedTarget);
    assertEquals(List.of(9, 8, 7), context.materializedBytes);
  }

  /** 窄端口只接收有序 Text/Media 片段：宿主接受细节（RESOURCE 物化、Session 引用、upload owner 释放）由宿主测试覆盖，adapter 不得触碰。 */
  @Test
  void submitsOrderedTextAndMediaPartsThroughNarrowPorts() {
    AtomicReference<List<PluginPromptContent>> submitted = new AtomicReference<>();
    when(promptTasks.submit(any(), any(), anyString(), any()))
        .thenAnswer(
            invocation -> {
              submitted.set(invocation.getArgument(3));
              return THREAD_ID;
            });
    when(promptTasks.await(any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("stop after preflight"));

    assertThrows(
        IllegalStateException.class,
        () -> adapter.prepare(new RecordingContext(), run("QUEUED", Map.of())));

    List<PluginPromptContent> contents = submitted.get();
    assertEquals(3, contents.size());
    assertTrue(((PluginPromptContent.Text) contents.get(0)).text().contains("Frozen manifest"));
    String label = ((PluginPromptContent.Text) contents.get(1)).text();
    assertTrue(label.startsWith("\nThe next attachment is "), label);
    PluginPromptContent.Media media =
        assertInstanceOf(PluginPromptContent.Media.class, contents.get(2));
    assertEquals(new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID), media.resource());
    verify(promptResources, never()).discard(any());
  }

  /** Prompt 任务端口异常作为准备失败原样传播，不丢弃已暂存媒体；续做时重新调用幂等端口恢复同一任务。 */
  @Test
  void promptSubmitExceptionPropagatesAndResumeRetriesSameOrigin() {
    IllegalStateException failure = new IllegalStateException("response lost after accept");
    when(promptTasks.submit(any(), any(), anyString(), any()))
        .thenThrow(failure)
        .thenReturn(THREAD_ID);
    when(promptTasks.await(any(), any(), any(), any())).thenReturn("enhanced prompt");
    when(comfy.upload(anyString(), anyString(), anyLong(), any(), any()))
        .thenReturn(new H3UploadedFile("11.png", "kk-studio/7", "input"));
    when(comfy.submit(any(), anyString())).thenReturn("p1");

    RecordingContext context = new RecordingContext();
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class, () -> adapter.prepare(context, run("QUEUED", Map.of())));
    assertSame(failure, thrown);
    verify(promptResources, never()).discard(any());
    assertEquals(
        List.of(
            ComfyuiCanvasFunctionAdapter.INITIALIZED,
            ComfyuiCanvasFunctionAdapter.PROMPT_SUBMITTING),
        context.stages);

    CanvasFunctionFrozenRun interrupted =
        run(ComfyuiCanvasFunctionAdapter.PROMPT_SUBMITTING, context.lastAdapterState);
    adapter.prepare(new RecordingContext(), interrupted).orElseThrow().submit();

    verify(promptTasks, times(2)).submit(any(), any(), anyString(), any());
    verify(promptTasks)
        .await(eq(new PluginPromptTaskOrigin(NODE, REQUEST)), eq(THREAD_ID), any(), any());
    verify(comfy).submit(any(), anyString());
  }

  @Test
  void comfySubmitFailureCauseSecretNeverAppearsInUnknownMessage() {
    // ComfyUI 提交失败同样不得把远端/请求原文拼进 UNKNOWN，且 checkpoint 停在提交前。
    String secret = "synthetic-secret path/to/agent.conf https://evil.example/leak";
    when(comfy.upload(anyString(), anyString(), anyLong(), any(), any()))
        .thenReturn(new H3UploadedFile("11.png", "kk-studio/7", "input"));
    when(comfy.submit(any(), anyString())).thenThrow(new IllegalStateException(secret));

    RecordingContext context = new RecordingContext();
    CanvasFunctionUnknownException unknown =
        assertThrows(
            CanvasFunctionUnknownException.class,
            () ->
                adapter
                    .prepare(
                        context,
                        run(
                            "QUEUED",
                            H3AdapterState.decode(Map.of())
                                .withSeed(1L)
                                .withEnhancedPrompt("enhanced")
                                .encode()))
                    .orElseThrow()
                    .submit());

    assertEquals(
        "workflow minimax-h3-ref2va ComfyUI submission outcome unknown;"
            + " automatic resubmission is forbidden",
        unknown.getMessage());
    assertFalse(unknown.getMessage().contains("synthetic-secret"));
    assertNull(unknown.getCause());
    assertEquals(
        List.of(
            ComfyuiCanvasFunctionAdapter.COMFY_UPLOADING,
            ComfyuiCanvasFunctionAdapter.COMFY_UPLOADING),
        context.stages);
    verify(comfy, never()).history(anyString());
  }

  /** ComfyUI 提交边界：未发出请求、未建立连接、/prompt 4xx 证明未创建；5xx 与超时保持 UNKNOWN。 */
  @Test
  void comfySubmissionNotSentOr4xxFailsWhile5xxAndTimeoutStayUnknown() {
    Map<String, Object> preEnhanced =
        H3AdapterState.decode(Map.of()).withSeed(1L).withEnhancedPrompt("enhanced").encode();
    when(comfy.upload(anyString(), anyString(), anyLong(), any(), any()))
        .thenReturn(new H3UploadedFile("11.png", "kk-studio/7", "input"));
    for (int status : List.of(400, 403, 429)) {
      doThrow(new ComfyuiHttpStatusException(status)).when(comfy).submit(any(), anyString());
      CanvasFunctionFailedException error =
          assertThrows(
              CanvasFunctionFailedException.class,
              () ->
                  adapter
                      .prepare(new RecordingContext(), run("QUEUED", preEnhanced))
                      .orElseThrow()
                      .submit());
      assertEquals("ComfyUI generation was not created: HTTP_" + status, error.getMessage());
      assertNull(error.getCause());
    }
    for (RuntimeException unknownFailure :
        List.of(
            new ComfyuiHttpStatusException(500),
            new ComfyuiHttpStatusException(503),
            new UncheckedIOException(new HttpTimeoutException("ComfyUI request timed out")))) {
      doThrow(unknownFailure).when(comfy).submit(any(), anyString());
      CanvasFunctionUnknownException error =
          assertThrows(
              CanvasFunctionUnknownException.class,
              () ->
                  adapter
                      .prepare(new RecordingContext(), run("QUEUED", preEnhanced))
                      .orElseThrow()
                      .submit());
      assertEquals(
          "workflow minimax-h3-ref2va ComfyUI submission outcome unknown;"
              + " automatic resubmission is forbidden",
          error.getMessage());
      assertNull(error.getCause());
    }
    doThrow(
            new ComfyuiRequestNotSentException(
                "ComfyUI request was not sent: Outbound HTTP connection failed"))
        .when(comfy)
        .submit(any(), anyString());
    CanvasFunctionFailedException notSent =
        assertThrows(
            CanvasFunctionFailedException.class,
            () ->
                adapter
                    .prepare(new RecordingContext(), run("QUEUED", preEnhanced))
                    .orElseThrow()
                    .submit());
    assertEquals("ComfyUI generation was not created: REQUEST_NOT_SENT", notSent.getMessage());
    assertNull(notSent.getCause());
  }

  /** 上传与绑定失败在准备阶段原样抛出，不产生外部提交；Run 停止时上传守卫原样拒绝。 */
  @Test
  void comfyPreparationFailuresPropagateWithoutSubmittingAndStoppedRunIsPreserved() {
    Map<String, Object> preEnhanced =
        H3AdapterState.decode(Map.of()).withSeed(1L).withEnhancedPrompt("enhanced").encode();
    String marker = "sensitive-upload-detail";
    doThrow(new IllegalStateException(marker))
        .when(comfy)
        .upload(anyString(), anyString(), anyLong(), any(), any());
    IllegalStateException uploadFailure =
        assertThrows(
            IllegalStateException.class,
            () -> adapter.prepare(new RecordingContext(), run("QUEUED", preEnhanced)));
    assertEquals(marker, uploadFailure.getMessage());
    verify(comfy, never()).submit(any(), anyString());

    doReturn(new H3UploadedFile("11.png", "kk-studio/7", "input"))
        .when(comfy)
        .upload(anyString(), anyString(), anyLong(), any(), any());
    Map<String, CanvasJson> invalidArgs = new LinkedHashMap<>();
    invalidArgs.put("prompt", new JsonText("animate it"));
    invalidArgs.put("ratio", new JsonText("16:9"));
    invalidArgs.put("duration", new JsonText("not-an-integer"));
    CanvasFunctionFrozenRun bindFailureRun =
        new CanvasFunctionFrozenRun(
            CANVAS,
            SPACE,
            NODE,
            "h3",
            REQUEST,
            new CanvasFunctionBinding(adapter.functions().get(0)),
            new JsonObject(invalidArgs),
            List.of(imageReference(RESOURCE)),
            List.of(
                new CanvasFunctionFrozenOutput(TARGET, 0, CanvasResourceKind.VIDEO, "result.mp4")),
            CanvasFunctionSubmitState.SUBMITTED,
            "QUEUED",
            preEnhanced);
    assertThrows(
        RuntimeException.class, () -> adapter.prepare(new RecordingContext(), bindFailureRun));
    verify(comfy, never()).submit(any(), anyString());

    RecordingContext stopped = new RecordingContext();
    stopped.running = false;
    IllegalStateException stoppedError =
        assertThrows(
            IllegalStateException.class,
            () -> adapter.prepare(stopped, run("QUEUED", preEnhanced)));
    assertTrue(stoppedError.getMessage().contains("run is no longer RUNNING"));
  }

  /** 提交前的输入准备失败仍按 FAILED 清理 staged media，且不得调用 submit。 */
  @Test
  void stagingFailureDiscardsPreviouslyPreparedMedia() {
    CanvasFunctionExecutionContext context = mock(CanvasFunctionExecutionContext.class);
    InputStream first = new ByteArrayInputStream(new byte[] {1, 2, 3});
    when(context.openOriginal(any()))
        .thenReturn(new CanvasFunctionResourceStream(first, 3L, first::close))
        .thenThrow(new IllegalStateException("second source unavailable"));

    assertThrows(
        IllegalStateException.class,
        () ->
            adapter.prepare(
                context,
                run(
                    "QUEUED",
                    Map.of(),
                    List.of(imageReference(RESOURCE), imageReference(SECOND_RESOURCE)))));

    verify(promptResources).discard(new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID));
    verify(promptTasks, never()).submit(any(), any(), anyString(), any());
  }

  /** 关闭原流失败发生在句柄已产生之后：该句柄必须已被登记清理，绝不留给耐久过期兜底。 */
  @Test
  void failingStreamCloseStillDiscardsItsStagedHandle() {
    CanvasFunctionExecutionContext context = mock(CanvasFunctionExecutionContext.class);
    InputStream content = new ByteArrayInputStream(new byte[] {1, 2, 3});
    when(context.openOriginal(any()))
        .thenReturn(
            new CanvasFunctionResourceStream(
                content,
                3L,
                () -> {
                  throw new IOException("close failed");
                }));
    PluginPromptResources.StagedResource handle =
        new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID);
    when(promptResources.stage(any(), any(), any(InputStream.class), anyLong())).thenReturn(handle);

    assertThrows(
        IllegalArgumentException.class,
        () -> adapter.prepare(context, run("QUEUED", Map.of(), List.of(imageReference(RESOURCE)))));

    verify(promptResources).discard(handle);
    verify(promptTasks, never()).submit(any(), any(), anyString(), any());
  }

  /** 后续准备失败必须清理每一个已登记句柄：前面成功的引用不能因为后面的引用失败而泄漏。 */
  @Test
  void laterPreparationFailureDiscardsEveryAlreadyStagedHandle() {
    CanvasFunctionExecutionContext context = mock(CanvasFunctionExecutionContext.class);
    PluginPromptResources.StagedResource firstHandle =
        new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID);
    PluginPromptResources.StagedResource secondHandle =
        new PluginPromptResources.StagedResource(new UUID(0L, 61L), new UUID(0L, 62L));
    when(context.openOriginal(any()))
        .thenReturn(stream())
        .thenReturn(stream())
        .thenThrow(new IllegalStateException("third source unavailable"));
    when(promptResources.stage(any(), any(), any(InputStream.class), anyLong()))
        .thenReturn(firstHandle, secondHandle);

    assertThrows(
        IllegalStateException.class,
        () ->
            adapter.prepare(
                context,
                run(
                    "QUEUED",
                    Map.of(),
                    List.of(
                        imageReference(RESOURCE),
                        imageReference(SECOND_RESOURCE),
                        imageReference(THIRD_RESOURCE)))));

    verify(promptResources).discard(firstHandle);
    verify(promptResources).discard(secondHandle);
    verify(promptTasks, never()).submit(any(), any(), anyString(), any());
  }

  /** 主失败是 Error 时身份必须原样保留：清理抛出的 Error 只作为 suppressed 附加，剩余句柄仍然继续清理。 */
  @Test
  void primaryErrorIsPreservedWhileCleanupErrorsAreSuppressedAndCleanupContinues() {
    CanvasFunctionExecutionContext context = mock(CanvasFunctionExecutionContext.class);
    PluginPromptResources.StagedResource firstHandle =
        new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID);
    PluginPromptResources.StagedResource secondHandle =
        new PluginPromptResources.StagedResource(new UUID(0L, 61L), new UUID(0L, 62L));
    AssertionError primary = new AssertionError("third source unavailable");
    LinkageError cleanupError = new LinkageError("discard failed");
    when(context.openOriginal(any())).thenReturn(stream()).thenReturn(stream()).thenThrow(primary);
    when(promptResources.stage(any(), any(), any(InputStream.class), anyLong()))
        .thenReturn(firstHandle, secondHandle);
    doThrow(cleanupError).when(promptResources).discard(firstHandle);

    AssertionError propagated =
        assertThrows(
            AssertionError.class,
            () ->
                adapter.prepare(
                    context,
                    run(
                        "QUEUED",
                        Map.of(),
                        List.of(
                            imageReference(RESOURCE),
                            imageReference(SECOND_RESOURCE),
                            imageReference(THIRD_RESOURCE)))));

    assertSame(primary, propagated, "the primary Error identity must survive cleanup");
    assertArrayEquals(new Throwable[] {cleanupError}, propagated.getSuppressed());
    verify(promptResources).discard(firstHandle);
    verify(promptResources).discard(secondHandle);
    verify(promptTasks, never()).submit(any(), any(), anyString(), any());
  }

  /** 清理期的 RuntimeException 只按去敏类型日志：它绝不进入主失败的传播链，主失败消息原样保留。 */
  @Test
  void cleanupRuntimeFailureNeverEntersThePrimaryFailureChain() {
    CanvasFunctionExecutionContext context = mock(CanvasFunctionExecutionContext.class);
    PluginPromptResources.StagedResource handle =
        new PluginPromptResources.StagedResource(UPLOAD_ID, BLOB_ID);
    when(context.openOriginal(any()))
        .thenReturn(stream())
        .thenThrow(new IllegalStateException("second source unavailable"));
    when(promptResources.stage(any(), any(), any(InputStream.class), anyLong())).thenReturn(handle);
    doThrow(new IllegalStateException("upload already consumed"))
        .when(promptResources)
        .discard(handle);

    IllegalStateException propagated =
        assertThrows(
            IllegalStateException.class,
            () ->
                adapter.prepare(
                    context,
                    run(
                        "QUEUED",
                        Map.of(),
                        List.of(imageReference(RESOURCE), imageReference(SECOND_RESOURCE)))));

    assertEquals("second source unavailable", propagated.getMessage());
    assertEquals(0, propagated.getSuppressed().length);
    verify(promptResources).discard(handle);
    verify(promptTasks, never()).submit(any(), any(), anyString(), any());
  }

  private static CanvasFunctionResourceStream stream() {
    InputStream content = new ByteArrayInputStream(new byte[] {1, 2, 3});
    return new CanvasFunctionResourceStream(content, 3L, content::close);
  }

  /** 移交后已有 harnessThreadId 时直接续等同一提示词任务，不重复 submit。 */
  @Test
  void handoverDuringPromptAwaitResumesSameTaskWithoutResubmitting() {
    when(promptTasks.submit(any(), any(), anyString(), any())).thenReturn(THREAD_ID);
    when(promptTasks.await(any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("prompt task caller is no longer active"))
        .thenReturn("enhanced prompt");
    when(comfy.upload(anyString(), anyString(), anyLong(), any(), any()))
        .thenReturn(new H3UploadedFile("11.png", "kk-studio/7", "input"));
    when(comfy.submit(any(), anyString())).thenReturn("p1");

    RecordingContext initialContext = new RecordingContext();
    assertThrows(
        IllegalStateException.class,
        () -> adapter.prepare(initialContext, run("QUEUED", Map.of())));

    CanvasFunctionFrozenRun resumed =
        run(ComfyuiCanvasFunctionAdapter.PROMPT_WAITING, initialContext.lastAdapterState);
    adapter.prepare(new RecordingContext(), resumed).orElseThrow().submit();

    verify(promptTasks, times(1)).submit(any(), any(), anyString(), any());
    verify(promptTasks, times(2))
        .await(eq(new PluginPromptTaskOrigin(NODE, REQUEST)), eq(THREAD_ID), any(), any());
    verify(comfy).submit(any(), anyString());
  }

  @Test
  void reusesCheckpointedUploadAndCancelsComfyOperation() {
    H3UploadedFile uploaded = new H3UploadedFile("11.png", "kk-studio/7", "input");
    H3AdapterState state =
        H3AdapterState.decode(Map.of())
            .withSeed(1L)
            .withEnhancedPrompt("enhanced")
            .withUpload(RESOURCE, uploaded);
    when(comfy.submit(any(), anyString())).thenReturn("p1");
    when(comfy.history("p1")).thenReturn(historySuccess("result.mp4", "video", "output"));
    when(comfy.download(any()))
        .thenReturn(new H3ComfyDownload(new ByteArrayInputStream(new byte[] {1}), 1L, "video/mp4"));

    adapter
        .prepare(
            new RecordingContext(),
            run(ComfyuiCanvasFunctionAdapter.COMFY_UPLOADING, state.encode()))
        .orElseThrow()
        .submit();
    verify(comfy, never()).upload(anyString(), anyString(), anyLong(), any(), any());

    H3AdapterState cancelState = state.withHarnessThreadId(THREAD_ID).withPromptId("p1");
    PluginPromptTaskOrigin origin = new PluginPromptTaskOrigin(NODE, REQUEST);
    adapter.cancel(run("SUBMITTED", cancelState.encode()));
    verify(promptTasks, never()).stop(origin, THREAD_ID);
    verify(comfy).cancelPending("p1");
  }

  @Test
  void disabledModelRemainsRegisteredAsUnavailableAndCompleteNeedsNoClient() {
    ComfyuiCanvasFunctionAdapter disabledAdapter = newAdapter(h3Settings(false, 1L, 1_000L));
    assertFalse(disabledAdapter.enabled());
    assertEquals(H3WorkflowBuilder.WORKFLOW_ID, disabledAdapter.functions().get(0).name());
    assertFalse(disabledAdapter.unavailableReason().isBlank());
    assertEquals(
        List.of(TARGET),
        disabledAdapter.execute(
            new RecordingContext(),
            run(
                ComfyuiCanvasFunctionAdapter.COMPLETE,
                H3AdapterState.decode(Map.of()).withSeed(1L).withPromptId("p1").encode())));
  }

  /** 只有 ComfyUI 报告失败才算失败；到时限还没结束时外部任务仍可能完成。 */
  @Test
  void reportedFailureFailsWhileAnUnfinishedPromptStaysResumable() {
    when(comfy.history("p1"))
        .thenReturn(H3ComfyHistory.error("ComfyUI execution failed with status=error"));
    CanvasFunctionFailedException failed =
        assertThrows(
            CanvasFunctionFailedException.class,
            () -> adapter.execute(new RecordingContext(), submittedRun()));
    assertEquals("ComfyUI execution failed with status=error", failed.getMessage());

    when(comfy.history("p1")).thenReturn(H3ComfyHistory.pending());
    ComfyuiCanvasFunctionAdapter tinyWaitAdapter = newAdapter(h3Settings(true, 1L, 2L));
    CanvasFunctionUnknownException unfinished =
        assertThrows(
            CanvasFunctionUnknownException.class,
            () -> tinyWaitAdapter.execute(new RecordingContext(), submittedRun()));
    assertEquals("ComfyUI did not finish in time; resume to keep waiting", unfinished.getMessage());
  }

  /** 连接失败、超时与 5xx 不结束等待，任务完成后照常取回；到时限仍读不到时抛出读取失败。 */
  @Test
  void keepsPollingWhileHistoryIsTemporarilyUnreadable() {
    ComfyuiHttpStatusException unavailable = new ComfyuiHttpStatusException(503);
    when(comfy.history("p1"))
        .thenThrow(new ComfyuiUnreachableException("connection failed"))
        .thenThrow(new UncheckedIOException(new HttpTimeoutException("timed out")))
        .thenThrow(unavailable)
        .thenReturn(H3ComfyHistory.pending())
        .thenReturn(historySuccess("result.mp4", "video", "output"))
        .thenThrow(unavailable);
    when(comfy.download(any()))
        .thenReturn(new H3ComfyDownload(new ByteArrayInputStream(new byte[] {1}), 1L, "video/mp4"));

    assertEquals(List.of(TARGET), adapter.execute(new RecordingContext(), submittedRun()));
    verify(comfy, times(5)).history("p1");

    ComfyuiCanvasFunctionAdapter tinyWaitAdapter = newAdapter(h3Settings(true, 1L, 2L));
    assertSame(
        unavailable,
        assertThrows(
            ComfyuiHttpStatusException.class,
            () -> tinyWaitAdapter.execute(new RecordingContext(), submittedRun())));
  }

  /** 再读一次也不会改变的失败立即抛出，不等到时限。 */
  @Test
  void stopsPollingAfterAFailureThatReadingAgainCannotChange() {
    for (RuntimeException failure :
        List.of(
            new ComfyuiHttpStatusException(401),
            new ComfyuiHttpStatusException(404),
            new ComfyuiRequestNotSentException("credential unavailable"),
            new IllegalArgumentException("cannot parse ComfyUI JSON response"))) {
      clearInvocations(comfy);
      doThrow(failure).when(comfy).history("p1");
      assertSame(
          failure,
          assertThrows(
              RuntimeException.class,
              () -> adapter.execute(new RecordingContext(), submittedRun())));
      verify(comfy).history("p1");
    }
  }

  @Test
  void stoppedRunDoesNotDownloadOutputs() {
    RecordingContext stopped = new RecordingContext();
    stopped.running = false;
    H3AdapterState ready =
        submittedState()
            .withOutputs(List.of(new H3OutputDescriptor("result.mp4", "video", "output")));
    assertThrows(
        IllegalStateException.class,
        () ->
            adapter.execute(
                stopped, run(ComfyuiCanvasFunctionAdapter.COMFY_READY, ready.encode())));
  }

  @Test
  void cancelIgnoresMalformedStateAndIndependentComfyFailure() {
    adapter.cancel(run("SUBMITTED", Map.of("future", "unsupported")));

    H3AdapterState state =
        H3AdapterState.decode(Map.of())
            .withSeed(1L)
            .withHarnessThreadId(THREAD_ID)
            .withPromptId("p1");
    doThrow(new IllegalStateException("delete failed")).when(comfy).cancelPending("p1");
    assertDoesNotThrow(() -> adapter.cancel(run("SUBMITTED", state.encode())));
    verify(promptTasks, never()).stop(new PluginPromptTaskOrigin(NODE, REQUEST), THREAD_ID);
  }

  private static H3AdapterState submittedState() {
    return H3AdapterState.decode(Map.of())
        .withSeed(1L)
        .withEnhancedPrompt("enhanced")
        .withPromptId("p1");
  }

  private CanvasFunctionFrozenRun submittedRun() {
    return run("SUBMITTED", submittedState().encode());
  }

  private CanvasFunctionFrozenRun run(String stage, Map<String, Object> state) {
    return run(stage, state, List.of(imageReference(RESOURCE)));
  }

  private CanvasFunctionFrozenRun run(
      String stage, Map<String, Object> state, List<CanvasFunctionFrozenReference> manifest) {
    Map<String, CanvasJson> argsMap = new LinkedHashMap<>();
    argsMap.put("prompt", new JsonText("animate it"));
    argsMap.put("ratio", new JsonText("16:9"));
    argsMap.put("duration", new JsonNumber(BigDecimal.valueOf(5)));
    return new CanvasFunctionFrozenRun(
        CANVAS,
        SPACE,
        NODE,
        "h3",
        REQUEST,
        new CanvasFunctionBinding(adapter.functions().get(0)),
        new JsonObject(argsMap),
        manifest,
        List.of(new CanvasFunctionFrozenOutput(TARGET, 0, CanvasResourceKind.VIDEO, "result.mp4")),
        CanvasFunctionSubmitState.SUBMITTED,
        stage,
        state);
  }

  private static CanvasFunctionFrozenReference imageReference(UUID resourceId) {
    return new CanvasFunctionFrozenReference(
        SOURCE_NODE,
        0,
        resourceId,
        resourceId,
        CanvasResourceKind.IMAGE,
        "source.png",
        "image/png",
        3L,
        512L,
        512L,
        null);
  }

  private static final class RecordingContext implements CanvasFunctionExecutionContext {
    private final List<String> stages = new ArrayList<>();
    private Map<String, Object> lastAdapterState = Map.of();
    private UUID materializedTarget;
    private List<Integer> materializedBytes;
    private boolean running = true;

    @Override
    public void checkpoint(String stage, Map<String, Object> adapterState) {
      stages.add(stage);
      this.lastAdapterState = adapterState;
    }

    @Override
    public boolean isRunning() {
      return running;
    }

    @Override
    public CanvasFunctionResourceStream openOriginal(CanvasFunctionFrozenReference reference) {
      ByteArrayInputStream stream = new ByteArrayInputStream(new byte[] {1, 2, 3});
      return new CanvasFunctionResourceStream(stream, 3L, () -> {});
    }

    @Override
    public UUID materializeOutput(CanvasFunctionFrozenOutput output, InputStream content) {
      materializedTarget = output.resourceId();
      try {
        byte[] bytes = content.readAllBytes();
        materializedBytes = new ArrayList<>();
        for (byte b : bytes) {
          materializedBytes.add((int) b);
        }
      } catch (Exception error) {
        throw new RuntimeException(error);
      }
      return output.resourceId();
    }

    @Override
    public UUID materializeTextOutput(CanvasFunctionFrozenOutput output, String text) {
      throw new UnsupportedOperationException("H3 output is a media slot");
    }
  }
}
