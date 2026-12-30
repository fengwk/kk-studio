package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolEditReview;
import fun.fengwk.kkstudio.harness.codec.ToolEditReviewJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.environment.capability.ExpectedFile;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.spi.ToolResultSizeLimits;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.TestToolContexts;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolContribution;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** {@link EditReviewPreflight}：只读预览准备、成功 Ask 构造以及各种 transport / 畸形 / 超大结果降级为 Deny。 */
class EditReviewPreflightTest {

  @FunctionalInterface
  private interface Invoker {
    EnvironmentCapabilityExecutionHandle invoke(
        EnvironmentId envId,
        EnvironmentCapabilityExecutionRequest request,
        EnvironmentCapabilityExecutionListener listener);
  }

  private static EnvironmentCapabilityTransport transport(Invoker invoker) {
    return new EnvironmentCapabilityTransport() {
      @Override
      public EnvironmentCapabilityExecutionHandle invoke(
          EnvironmentId envId,
          EnvironmentCapabilityExecutionRequest request,
          EnvironmentCapabilityExecutionListener listener) {
        return invoker.invoke(envId, request, listener);
      }

      @Override
      public EnvironmentCapabilityExecutionHandle attach(
          EnvironmentId environmentId,
          Long invocationId,
          String capability,
          EnvironmentCapabilityExecutionListener listener) {
        throw new UnsupportedOperationException();
      }
    };
  }

  private static final EnvironmentId ENV_ID = EnvironmentId.parse("1118481");
  private static final String VALID_SHA =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String VALID_PATH = "/srv/repo/App.java";
  private static final String VALID_DIFF = "-1|old\n+1|new";
  private static final String VALID_REVIEW_JSON =
      "{\"path\":\""
          + VALID_PATH
          + "\",\"diff\":\"-1|old\\n+1|new\",\"sha256\":\""
          + VALID_SHA
          + "\"}";
  private static final String VALID_LOSSY_REVIEW_JSON =
      "{\"path\":\""
          + VALID_PATH
          + "\",\"diff\":\"-1|old\\n+1|new\",\"sha256\":\""
          + VALID_SHA
          + "\",\"lossyDecode\":{\"encoding\":\"GB18030\",\"invalidSequences\":2}}";

  @Test
  void successfulPreviewReturnsAskWithFrozenReview() {
    AtomicBoolean executed = new AtomicBoolean();
    EnvironmentCapabilityTransport transport =
        transport(
            (envId, request, listener) -> {
              executed.set(true);
              assertEquals(ENV_ID, envId);
              assertEquals(EnvironmentCapabilityIds.FS_EDIT_PREVIEW, request.descriptor().id());
              assertEquals("1080P", request.imageInputTier());
              // 预览不是 Thread Tool body：退出通知只应被安全忽略。
              listener.onExitConfirmed();
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(new JsonResultContent(VALID_REVIEW_JSON)),
                      false,
                      "{}"));
              return new FakeHandle();
            });

    ToolGateway.PreflightResult result =
        EditReviewPreflight.prepare(
            transport,
            createRequest(),
            "Permission rules require approval",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");

    assertTrue(executed.get());
    ToolGateway.Ask ask = assertInstanceOf(ToolGateway.Ask.class, result);
    assertEquals("Permission rules require approval", ask.reason());
    ToolEditReview review = ask.editReview();
    assertEquals(new ExpectedFile(VALID_PATH, VALID_SHA), review.expectedFile());
    assertEquals(VALID_DIFF, review.diff());
  }

  @Test
  void successfulPreviewCarriesLossyDecodeAndReservesItsNoteLine() {
    EnvironmentCapabilityTransport transport =
        transport(
            (envId, request, listener) -> {
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(new JsonResultContent(VALID_LOSSY_REVIEW_JSON)),
                      false,
                      "{}"));
              return new FakeHandle();
            });

    ToolGateway.PreflightResult result =
        EditReviewPreflight.prepare(
            transport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");

    ToolEditReview review = assertInstanceOf(ToolGateway.Ask.class, result).editReview();
    assertEquals(new ToolEditReview.LossyDecode("GB18030", 2), review.lossyDecode());
    assertEquals(
        "Edited successfully.\nReplacements: "
            + Long.MAX_VALUE
            + "\nNote: the original file contains "
            + Long.MAX_VALUE
            + " byte sequences that are not valid GB18030, shown as U+FFFD (�); those still"
            + " present were saved as U+FFFD, so their original bytes are lost.",
        EditReviewPreflight.projectedResultText(review));
  }

  /** 有损解码说明也必须进入结果尺寸预算：同样的 diff 不含该行时可放下，含有时必须拒绝。 */
  @Test
  void lossyDecodeNoteLinePushesProjectedResultOverTheLimit() {
    int limit = ToolResultSizeLimits.MAX_TERMINAL_RESULT_UTF8_BYTES;
    ToolEditReview base = reviewOf(1, null);
    int diffLength = limit - encodedLength(base) + 1;

    assertTrue(encodedLength(reviewOf(diffLength, null)) <= limit);
    ToolEditReview lossy = reviewOf(diffLength, new ToolEditReview.LossyDecode("GB18030", 2));
    assertTrue(encodedLength(lossy) > limit);

    String reviewJson = writeReviewJson(lossy);
    EnvironmentCapabilityTransport transport =
        transport(
            (envId, request, listener) -> {
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(new JsonResultContent(reviewJson)),
                      false,
                      "{}"));
              return new FakeHandle();
            });

    ToolGateway.PreflightResult result =
        EditReviewPreflight.prepare(
            transport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    ToolGateway.Deny deny = assertInstanceOf(ToolGateway.Deny.class, result);
    assertTrue(deny.error().message().contains("exceeds the result limit"));
  }

  @Test
  void transportThrowsExceptionDirectlyReturnsDeny() {
    EnvironmentCapabilityTransport busyTransport =
        transport(
            (envId, request, listener) -> {
              throw new EnvironmentCapabilityBusyException("daemon busy");
            });
    ToolGateway.PreflightResult busyResult =
        EditReviewPreflight.prepare(
            busyTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    ToolGateway.Deny busyDeny = assertInstanceOf(ToolGateway.Deny.class, busyResult);
    assertEquals("EDIT_REVIEW_FAILED", busyDeny.error().kind());
    assertTrue(busyDeny.error().message().contains("daemon busy"));

    EnvironmentCapabilityTransport unavailableTransport =
        transport(
            (envId, request, listener) -> {
              throw new EnvironmentCapabilityUnavailableException("daemon offline");
            });
    ToolGateway.PreflightResult unavailResult =
        EditReviewPreflight.prepare(
            unavailableTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    ToolGateway.Deny unavailDeny = assertInstanceOf(ToolGateway.Deny.class, unavailResult);
    assertEquals("EDIT_REVIEW_FAILED", unavailDeny.error().kind());
    assertTrue(unavailDeny.error().message().contains("daemon offline"));
  }

  @Test
  void transportReturningNullHandleReturnsDeny() {
    EnvironmentCapabilityTransport nullHandleTransport =
        transport((envId, request, listener) -> null);
    ToolGateway.PreflightResult result =
        EditReviewPreflight.prepare(
            nullHandleTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    ToolGateway.Deny deny = assertInstanceOf(ToolGateway.Deny.class, result);
    assertEquals("EDIT_REVIEW_FAILED", deny.error().kind());
    assertTrue(
        deny.error().message().contains("Edit preview transport returned no execution handle"));
  }

  @Test
  void transportListenerReportsErrorReturnsDeny() {
    EnvironmentCapabilityTransport errorTransport =
        transport(
            (envId, request, listener) -> {
              listener.onError(new IllegalStateException("preview failed on daemon"));
              return new FakeHandle();
            });
    ToolGateway.PreflightResult result =
        EditReviewPreflight.prepare(
            errorTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    ToolGateway.Deny deny = assertInstanceOf(ToolGateway.Deny.class, result);
    assertEquals("EDIT_REVIEW_FAILED", deny.error().kind());
    assertTrue(deny.error().message().contains("preview failed on daemon"));
  }

  @Test
  void previewResultErrorReturnsDeny() {
    // 带有 text error description
    EnvironmentCapabilityTransport errorResultTransport =
        transport(
            (envId, request, listener) -> {
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(new TextResultContent("File not found on disk: before\0after")),
                      true,
                      "{}"));
              return new FakeHandle();
            });
    ToolGateway.PreflightResult result =
        EditReviewPreflight.prepare(
            errorResultTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    ToolGateway.Deny deny = assertInstanceOf(ToolGateway.Deny.class, result);
    assertEquals("EDIT_REVIEW_FAILED", deny.error().kind());
    assertTrue(deny.error().message().contains("File not found on disk: before�after"));

    // error 为 true 但没有 text content
    EnvironmentCapabilityTransport blankErrorTransport =
        transport(
            (envId, request, listener) -> {
              listener.onComplete(
                  new EnvironmentCapabilityResult(request.call().id(), List.of(), true, "{}"));
              return new FakeHandle();
            });
    ToolGateway.PreflightResult blankResult =
        EditReviewPreflight.prepare(
            blankErrorTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    ToolGateway.Deny blankDeny = assertInstanceOf(ToolGateway.Deny.class, blankResult);
    assertTrue(
        blankDeny.error().message().contains("Edit preview failed without an error description"));
  }

  @Test
  void previewResultWithMismatchedCallIdOrMalformedContentReturnsDeny() {
    // Mismatched call ID
    EnvironmentCapabilityTransport mismatchIdTransport =
        transport(
            (envId, request, listener) -> {
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      "different-call-id",
                      List.of(new JsonResultContent(VALID_REVIEW_JSON)),
                      false,
                      "{}"));
              return new FakeHandle();
            });
    ToolGateway.PreflightResult mismatchResult =
        EditReviewPreflight.prepare(
            mismatchIdTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    ToolGateway.Deny mismatchDeny = assertInstanceOf(ToolGateway.Deny.class, mismatchResult);
    assertTrue(mismatchDeny.error().message().contains("mismatched call ID"));

    // null result
    EnvironmentCapabilityTransport nullResultTransport =
        transport(
            (envId, request, listener) -> {
              listener.onComplete(null);
              return new FakeHandle();
            });
    ToolGateway.PreflightResult nullResult =
        EditReviewPreflight.prepare(
            nullResultTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    assertInstanceOf(ToolGateway.Deny.class, nullResult);

    // Non-JSON content
    EnvironmentCapabilityTransport nonJsonTransport =
        transport(
            (envId, request, listener) -> {
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(new TextResultContent("not-json")),
                      false,
                      "{}"));
              return new FakeHandle();
            });
    ToolGateway.PreflightResult nonJsonResult =
        EditReviewPreflight.prepare(
            nonJsonTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    ToolGateway.Deny nonJsonDeny = assertInstanceOf(ToolGateway.Deny.class, nonJsonResult);
    assertTrue(
        nonJsonDeny
            .error()
            .message()
            .contains("Edit preview must return one complete JSON review"));

    // Multiple contents
    EnvironmentCapabilityTransport multipleContentTransport =
        transport(
            (envId, request, listener) -> {
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(
                          new JsonResultContent(VALID_REVIEW_JSON), new TextResultContent("extra")),
                      false,
                      "{}"));
              return new FakeHandle();
            });
    ToolGateway.PreflightResult multipleResult =
        EditReviewPreflight.prepare(
            multipleContentTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    assertInstanceOf(ToolGateway.Deny.class, multipleResult);
  }

  /** 写文件预览：路径进入真实成功正文与 writeReview 后超过 1 MiB 时必须拒绝，即使旧 edit 模板不超限。 */
  @Test
  void writePreviewLongPathExceedingRealWriteResultLimitReturnsDeny() {
    int limit = ToolResultSizeLimits.MAX_TERMINAL_RESULT_UTF8_BYTES;
    String longPath = "/" + "a".repeat(4096);
    ToolEditReview base = new ToolEditReview(new ExpectedFile(longPath, null), "+1|x", null);
    ToolResult baseProjected =
        new ToolResult(
            "call-1",
            List.of(new TextResultContent("Edited successfully.\nReplacements: " + Long.MAX_VALUE)),
            false,
            JsonValues.write(
                JsonNodeFactory.instance
                    .objectNode()
                    .set("editReview", new ToolEditReviewJsonCodec().encodeNode(base))));
    int baseEncoded =
        ToolResultJsonCodec.encode(baseProjected).getBytes(StandardCharsets.UTF_8).length;
    int diffLength = 1 + (limit - 512 - baseEncoded);
    String diff = "+1|" + "x".repeat(diffLength);
    assertTrue(baseEncoded + (diffLength - 1) <= limit);

    ToolEditReview review = new ToolEditReview(new ExpectedFile(longPath, null), diff, null);
    ToolResult realWriteProjected =
        new ToolResult(
            "call-1",
            List.of(new TextResultContent(EditReviewPreflight.projectedWriteResultText(review))),
            false,
            JsonValues.write(
                JsonNodeFactory.instance
                    .objectNode()
                    .set("writeReview", new ToolEditReviewJsonCodec().encodeNode(review))));
    assertTrue(
        ToolResultJsonCodec.exceedsEncodedUtf8Bytes(realWriteProjected, limit),
        "real write text body and writeReview key push canonical result over 1 MiB");

    String reviewJson = JsonValues.write(new ToolEditReviewJsonCodec().encodeNode(review));
    EnvironmentCapabilityTransport transport =
        transport(
            (envId, request, listener) -> {
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(new JsonResultContent(reviewJson)),
                      false,
                      "{}"));
              return new FakeHandle();
            });

    ToolGateway.PreflightResult result =
        EditReviewPreflight.prepare(
            transport,
            createWriteRequest(),
            "Permission rules require approval",
            EnvironmentCapabilityIds.FS_WRITE_PREVIEW,
            "1080P");

    ToolGateway.Deny deny = assertInstanceOf(ToolGateway.Deny.class, result);
    assertEquals("EDIT_REVIEW_FAILED", deny.error().kind());
    assertTrue(deny.error().message().contains("exceeds the result limit"));
  }

  /** 写文件投影正文使用 Created/Overwrote 真实模板与路径，不带替换计数行。 */
  @Test
  void projectedWriteResultTextMatchesWriteSuccessBody() {
    assertEquals(
        "Created /srv/repo/new.txt successfully.",
        EditReviewPreflight.projectedWriteResultText(
            new ToolEditReview(new ExpectedFile("/srv/repo/new.txt", null), "+1|new", null)));
    assertEquals(
        "Overwrote " + VALID_PATH + " successfully.",
        EditReviewPreflight.projectedWriteResultText(reviewOf(1, null)));
    ToolEditReview lossy =
        new ToolEditReview(
            new ExpectedFile("/srv/repo/new.txt", null),
            "+1|new",
            new ToolEditReview.LossyDecode("GB18030", 1));
    assertTrue(
        EditReviewPreflight.projectedWriteResultText(lossy)
            .startsWith(
                "Created /srv/repo/new.txt successfully.\nNote: the original file contains "));
  }

  @Test
  void previewResultExceedingSizeLimitReturnsDeny() {
    String hugeDiff = "x".repeat(ToolResultSizeLimits.MAX_TERMINAL_RESULT_UTF8_BYTES - 200);
    String hugeReviewJson =
        "{\"path\":\""
            + VALID_PATH
            + "\",\"diff\":\""
            + hugeDiff
            + "\",\"sha256\":\""
            + VALID_SHA
            + "\"}";

    EnvironmentCapabilityTransport hugeTransport =
        transport(
            (envId, request, listener) -> {
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(new JsonResultContent(hugeReviewJson)),
                      false,
                      "{}"));
              return new FakeHandle();
            });

    ToolGateway.PreflightResult result =
        EditReviewPreflight.prepare(
            hugeTransport,
            createRequest(),
            "reason",
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            "1080P");
    ToolGateway.Deny deny = assertInstanceOf(ToolGateway.Deny.class, result);
    assertEquals("EDIT_REVIEW_FAILED", deny.error().kind());
    assertTrue(deny.error().message().contains("exceeds the result limit"));
  }

  @Test
  void interruptedThreadTerminatesUnansweredPreviewAndRestoresFlag() {
    FakeHandle handle = new FakeHandle();
    EnvironmentCapabilityTransport transport = transport((envId, request, listener) -> handle);

    Thread.currentThread().interrupt();
    try {
      ToolGateway.PreflightResult result =
          EditReviewPreflight.prepare(
              transport,
              createRequest(),
              "reason",
              EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
              "1080P");
      ToolGateway.Deny deny = assertInstanceOf(ToolGateway.Deny.class, result);
      assertEquals("EDIT_REVIEW_FAILED", deny.error().kind());
      assertTrue(handle.isCancelled());
      assertEquals(List.of(EnvironmentCapabilityTerminationCause.CANCELLED), handle.terminations);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      // 清除中断标记，避免影响后续测试
      Thread.interrupted();
    }
  }

  private static ToolEditReview reviewOf(int diffLength, ToolEditReview.LossyDecode lossyDecode) {
    return new ToolEditReview(
        new ExpectedFile(VALID_PATH, VALID_SHA), "+1|" + "x".repeat(diffLength), lossyDecode);
  }

  private static int encodedLength(ToolEditReview review) {
    var details = JsonNodeFactory.instance.objectNode();
    details.set("editReview", new ToolEditReviewJsonCodec().encodeNode(review));
    ToolResult projected =
        new ToolResult(
            "call-1",
            List.of(new TextResultContent(EditReviewPreflight.projectedResultText(review))),
            false,
            JsonValues.write(details));
    return ToolResultJsonCodec.encode(projected).getBytes(StandardCharsets.UTF_8).length;
  }

  private static String writeReviewJson(ToolEditReview review) {
    return new ToolEditReviewJsonCodec().encodeNode(review).toString();
  }

  static ToolInvocationRequest createRequest() {
    ToolContribution contribution =
        ToolGatewayTestSupport.defaultCatalog().findTool("edit").orElseThrow();
    String args =
        "{\"path\":\"/srv/repo/App.java\",\"edits\":[{\"old_string\":\"old\",\"new_string\":\"new\"}]}";
    return new ToolInvocationRequest(
        new ToolCall("call-1", "edit", args),
        new ToolBinding(
            contribution.definition(),
            EnvironmentSupport.REQUIRED,
            ENV_ID,
            "env-1",
            (ENV_ID) == null ? null : "/workspace"));
  }

  private static ToolInvocationRequest createWriteRequest() {
    ToolContribution contribution =
        ToolGatewayTestSupport.defaultCatalog().findTool("write").orElseThrow();
    String args = "{\"path\":\"" + VALID_PATH + "\",\"content\":\"new\"}";
    return new ToolInvocationRequest(
        new ToolCall("call-1", "write", args),
        new ToolBinding(
            contribution.definition(), EnvironmentSupport.REQUIRED, ENV_ID, "env-1", "/workspace"));
  }

  @Test
  void relativePreviewAndExecutionUseIdenticalFrozenPaths() throws Exception {
    ToolInvocationRequest original = createRequest();
    ToolCall raw =
        new ToolCall(
            "relative-edit",
            "edit",
            "{\"path\":\"sub/../App.java\",\"workdir\":\"../repo\",\"edits\":[{\"old_string\":\"old\",\"new_string\":\"new\"}]}");
    ToolBinding old = original.binding();
    ToolBinding binding =
        new ToolBinding(
            old.definition(),
            old.environmentSupport(),
            old.environmentId(),
            old.environmentName(),
            "/srv/work");
    ToolInvocationRequest preview = new ToolInvocationRequest(raw, binding);
    List<String> paths = new ArrayList<>();
    EnvironmentCapabilityTransport transport =
        transport(
            (env, request, listener) -> {
              paths.add(JsonValues.readTree(request.call().argumentsJson()).path("path").asText());
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(new JsonResultContent(VALID_REVIEW_JSON)),
                      false,
                      "{}"));
              return new FakeHandle();
            });
    ToolGateway.Ask ask =
        assertInstanceOf(
            ToolGateway.Ask.class,
            EditReviewPreflight.prepare(
                transport, preview, "review", EnvironmentCapabilityIds.FS_EDIT_PREVIEW, "1080P"));
    ToolInvocationRequest replay = new ToolInvocationRequest(raw, binding);
    new PlatformBoundEnvironment(
            ENV_ID,
            transport,
            raw.id(),
            ask.editReview().expectedFile(),
            new ToolGatewayTestSupport.RecordingRemoteExecutions(),
            null,
            binding.workdir(),
            "1080P",
            () -> nextTestId())
        .execute(
            EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_EDIT),
            new ToolExecutionRequest(
                binding.descriptor(),
                replay.call(),
                Duration.ofSeconds(10),
                TestToolContexts.withoutEnvironment()),
            ignored -> {});
    assertEquals(List.of(VALID_PATH, VALID_PATH), paths);
    assertEquals(VALID_PATH, ask.editReview().expectedFile().path());
    assertTrue(raw.argumentsJson().contains("sub/../App.java"));
  }

  private static final class FakeHandle implements EnvironmentCapabilityExecutionHandle {
    private final AtomicBoolean cancelled = new AtomicBoolean();
    final List<EnvironmentCapabilityTerminationCause> terminations = new ArrayList<>();

    @Override
    public void cancel() {
      cancelled.set(true);
    }

    @Override
    public boolean isCancelled() {
      return cancelled.get();
    }

    @Override
    public void terminate(EnvironmentCapabilityTerminationCause cause) {
      terminations.add(cause);
      cancel();
    }

    @Override
    public Duration terminalDeliveryGrace() {
      return Duration.ZERO;
    }
  }
}
