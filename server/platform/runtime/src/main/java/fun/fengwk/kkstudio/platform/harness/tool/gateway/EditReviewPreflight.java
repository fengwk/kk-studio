package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.text.NullCharacters;
import fun.fengwk.kkstudio.harness.api.tool.ToolEditReview;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.codec.ToolEditReviewJsonCodec;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.spi.ToolResultSizeLimits;
import fun.fengwk.kkstudio.harness.tool.ToolErrorGuidance;
import fun.fengwk.kkstudio.harness.tool.ToolErrorGuidance.ExecutionFact;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * 事务外只读预览：成功才进入审批，任何预览失败都明确拒绝本次编辑而非允许盲批。
 *
 * <p>预览发生在 Tool body 之前，不属于 Thread Tool 执行账本，因此其远端退出通知不登记运行时执行事实。
 */
final class EditReviewPreflight {

  static final String FAILED_KIND = "EDIT_REVIEW_FAILED";
  private static final ToolEditReviewJsonCodec JSON = new ToolEditReviewJsonCodec();

  /** 预览阶段还不知道真实替换数：用 long 最大值同时预留最长数字与复数文案。 */
  private static final long MAX_REPLACEMENTS = Long.MAX_VALUE;

  private EditReviewPreflight() {}

  static ToolGateway.PreflightResult prepare(
      EnvironmentCapabilityTransport transport,
      ToolInvocationRequest request,
      String reason,
      EnvironmentCapabilityId previewCapabilityId,
      String imageInputTier) {
    EnvironmentCapabilityDescriptor descriptor =
        EnvironmentCapabilityCatalog.require(previewCapabilityId);
    String previewId = UUID.randomUUID().toString();
    CompletableFuture<EnvironmentCapabilityResult> completion = new CompletableFuture<>();
    EnvironmentCapabilityExecutionHandle handle;
    try {
      handle =
          transport.invoke(
              request.binding().environmentId(),
              new EnvironmentCapabilityExecutionRequest(
                  descriptor,
                  new EnvironmentCapabilityCall(previewId, request.call().argumentsJson()),
                  descriptor.defaultTimeout(),
                  null,
                  null,
                  imageInputTier),
              new EnvironmentCapabilityExecutionListener() {
                @Override
                public void onComplete(EnvironmentCapabilityResult result) {
                  completion.complete(result);
                }

                @Override
                public void onError(Throwable error) {
                  completion.completeExceptionally(error);
                }

                @Override
                public void onExitConfirmed() {
                  // 审批前预览是独立只读调用，不属于 Thread Tool body 执行账本，无需登记远端退出。
                }
              });
      if (handle == null) {
        throw new IllegalStateException("Edit preview transport returned no execution handle");
      }
    } catch (RuntimeException failure) {
      return denied(failure);
    }

    try {
      EnvironmentCapabilityResult result =
          completion.get(descriptor.defaultTimeout().toMillis(), TimeUnit.MILLISECONDS);
      ToolEditReview review = decode(previewId, result);
      if (EnvironmentCapabilityIds.FS_EDIT_PREVIEW.equals(previewCapabilityId)
          && review.expectedFile().sha256() == null) {
        throw new IllegalArgumentException(
            "Edit preview must return a SHA-256 for an existing file");
      }
      // Project the write/edit success body and details key so the canonical result is sized before
      // approval.
      boolean writePreview = EnvironmentCapabilityIds.FS_WRITE_PREVIEW.equals(previewCapabilityId);
      ObjectNode details = JsonNodeFactory.instance.objectNode();
      details.set(writePreview ? "writeReview" : "editReview", JSON.encodeNode(review));
      String resultText =
          writePreview ? projectedWriteResultText(review) : projectedResultText(review);
      ToolResult projected =
          new ToolResult(
              request.call().id(),
              List.of(new TextResultContent(resultText)),
              false,
              JsonValues.write(details));
      if (ToolResultJsonCodec.exceedsEncodedUtf8Bytes(
          projected, ToolResultSizeLimits.MAX_TERMINAL_RESULT_UTF8_BYTES)) {
        throw new IllegalArgumentException(
            "Complete edit review exceeds the result limit; split this edit into smaller changes");
      }
      return new ToolGateway.Ask(reason, review);
    } catch (InterruptedException | TimeoutException failure) {
      boolean interrupted = failure instanceof InterruptedException;
      RemoteToolExecution.terminate(
          handle,
          interrupted
              ? EnvironmentCapabilityTerminationCause.CANCELLED
              : EnvironmentCapabilityTerminationCause.TIMED_OUT,
          failure);
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
      return denied(failure);
    } catch (ExecutionException failure) {
      return denied(failure.getCause());
    } catch (RuntimeException failure) {
      return denied(failure);
    }
  }

  /**
   * 编辑预览的结果正文保守投影：真实替换数未知时同时预留最长数字与复数文案。
   *
   * <p>{@code lossyDecode} 存在时 Daemon 会在成功正文后追加有损说明，因此该行也必须进入结果尺寸预算。
   */
  static String projectedResultText(ToolEditReview review) {
    return "Edited successfully.\nReplacements: " + MAX_REPLACEMENTS + lossyNoteSuffix(review);
  }

  /** 对照 Daemon writeCapability 的成功正文：Created/Overwrote + path + successfully.，可选有损保存说明。 */
  static String projectedWriteResultText(ToolEditReview review) {
    String action = review.expectedFile().sha256() == null ? "Created " : "Overwrote ";
    return action + review.expectedFile().path() + " successfully." + lossyNoteSuffix(review);
  }

  private static String lossyNoteSuffix(ToolEditReview review) {
    if (review.lossyDecode() == null) {
      return "";
    }
    return "\nNote: the original file contains "
        + MAX_REPLACEMENTS
        + " byte sequences that are not valid "
        + review.lossyDecode().encoding()
        + ", shown as U+FFFD (�); those still present were saved as U+FFFD, so their original"
        + " bytes are lost.";
  }

  private static ToolEditReview decode(String previewId, EnvironmentCapabilityResult result) {
    if (result == null || !previewId.equals(result.callId())) {
      throw new IllegalArgumentException("Edit preview returned a mismatched call ID");
    }
    if (result.error()) {
      String message =
          result.contents().stream()
              .filter(TextResultContent.class::isInstance)
              .map(TextResultContent.class::cast)
              .map(TextResultContent::text)
              .collect(Collectors.joining("\n"));
      throw new IllegalArgumentException(
          message.isBlank() ? "Edit preview failed without an error description" : message);
    }
    if (result.contents().size() != 1
        || !(result.contents().getFirst() instanceof JsonResultContent json)) {
      throw new IllegalArgumentException("Edit preview must return one complete JSON review");
    }
    ToolEditReview review = JSON.decode(json.json());
    // Only the display diff is sanitized; the approval must still bind the exact file identity.
    return new ToolEditReview(
        review.expectedFile(), NullCharacters.replace(review.diff()), review.lossyDecode());
  }

  private static ToolGateway.Deny denied(Throwable failure) {
    String description = failure.getMessage();
    if (description == null || description.isBlank()) {
      description = failure.getClass().getSimpleName();
    }
    return new ToolGateway.Deny(
        new ToolInvocationError(
            FAILED_KIND,
            ToolErrorGuidance.message(
                "Could not prepare edit review: " + NullCharacters.replace(description),
                ExecutionFact.NOT_EXECUTED,
                "Inspect the target file and Environment, then request a new edit review")));
  }
}
