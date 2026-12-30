package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platform.harness.http.request.HarnessRequestIds.parseId;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempReceiptMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.SetThreadYoloCommand;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessExecutionAbandonDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessImageInputTier;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessJobCancelDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelOverrideDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadYoloUpdateDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessToolApprovalDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessToolInputDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnSubmissionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Harness Runtime HTTP 请求的严格解析与 DTO-to-domain 映射。 */
public final class HarnessRuntimeRequestMapper {

  private HarnessRuntimeRequestMapper() {}

  public static ManualCompactionTarget toManualCompactionTarget(
      String threadId, HarnessThreadCompactDTO dto) {
    requireNonNull(dto, "compactDTO");
    boolean idle = dto.expectedHeadEntryId() != null;
    boolean active = dto.controlId() != null;
    if (idle == active) {
      throw DomainException.validation(
          "request", "exactly one of expectedHeadEntryId or controlId is required");
    }
    return new ManualCompactionTarget(
        parseId(threadId, "threadId"),
        idle ? parseId(dto.expectedHeadEntryId(), "expectedHeadEntryId") : null,
        active ? parseId(dto.controlId(), "controlId") : null);
  }

  public record ManualCompactionTarget(
      Long threadId, @Nullable Long expectedHeadEntryId, @Nullable Long controlId) {}

  public static TurnStopCommand toTurnStopCommand(
      String threadId, HarnessThreadStopDTO dto, Long actorId) {
    requireNonNull(dto, "stopDTO");
    return new TurnStopCommand(
        parseId(threadId, "threadId"),
        actorId,
        parseId(dto.getControlId(), "controlId"),
        parseUuid(dto.getStopRequestId(), "stopRequestId"),
        requireNonNegative(dto.getExpectedVersion(), "expectedVersion"));
  }

  /** 解析放弃退出确认目标；执行 id 与 Thread id 都是 规范正十进制字符串，expectedVersion 是 non-negative bigint。 */
  public static AbandonExecutionTarget toAbandonExecutionTarget(
      String threadId, String executionId, HarnessExecutionAbandonDTO dto) {
    requireNonNull(dto, "abandonDTO");
    return new AbandonExecutionTarget(
        parseId(threadId, "threadId"),
        parseId(executionId, "executionId"),
        requireNonNegative(dto.getExpectedVersion(), "expectedVersion"));
  }

  /** 已校验的放弃退出确认目标。 */
  public record AbandonExecutionTarget(Long threadId, Long executionId, long expectedVersion) {}

  public static Long toTurnYoloControlId(HarnessThreadYoloUpdateDTO dto) {
    requireNonNull(dto, "yoloUpdateDTO");
    return dto.getControlId() == null ? null : parseId(dto.getControlId(), "controlId");
  }

  public static JobCancelTarget toJobCancelTarget(String threadId, HarnessJobCancelDTO dto) {
    requireNonNull(dto, "jobCancelDTO");
    JobSource source = requireRequired(dto.source(), "source");
    String jobId = dto.jobId();
    if (jobId == null
        || jobId.isBlank()
        || jobId.getBytes(StandardCharsets.UTF_8).length > 256
        || jobId.codePoints().anyMatch(Character::isISOControl)) {
      throw DomainException.validation(
          "jobId", "jobId must contain 1 to 256 UTF-8 bytes and no control characters");
    }
    if (source == JobSource.KK) {
      parseId(jobId, "jobId");
    }
    return new JobCancelTarget(
        parseId(threadId, "threadId"), parseId(dto.controlId(), "controlId"), source, jobId);
  }

  public record JobCancelTarget(Long threadId, Long controlId, JobSource source, String jobId) {}

  public static SetThreadYoloCommand toSetThreadYoloCommand(
      String threadId, HarnessThreadYoloUpdateDTO dto) {
    requireNonNull(dto, "yoloUpdateDTO");
    return new SetThreadYoloCommand(
        parseId(threadId, "threadId"), requireBoolean(dto.getYoloEnabled(), "yoloEnabled"));
  }

  public static TurnToolInputSubmissionCommand toTurnToolInputCommand(
      HarnessToolInputDTO dto, Long threadId, Long invocationId, Long actorId) {
    requireNonNull(dto, "toolInputDTO");
    return validation(
        "toolInput",
        () ->
            switch (dto) {
              case HarnessToolInputDTO.Answer answer -> {
                Long controlId = parseId(answer.controlId(), "controlId");
                Long questionId = parseId(answer.questionId(), "questionId");
                if (!invocationId.equals(questionId)) {
                  throw DomainException.validation(
                      "questionId", "questionId must equal toolInvocationId in the path");
                }
                yield new TurnToolInputSubmissionCommand(
                    threadId,
                    actorId,
                    controlId,
                    questionId,
                    requireRequired(answer.submissionId(), "submissionId"),
                    false,
                    requireAnswers(answer.answers()));
              }
              case HarnessToolInputDTO.Decline decline -> new TurnToolInputSubmissionCommand(
                  threadId,
                  actorId,
                  parseId(decline.controlId(), "controlId"),
                  invocationId,
                  requireRequired(decline.submissionId(), "submissionId"),
                  true,
                  List.of());
            });
  }

  private static List<List<String>> requireAnswers(List<List<String>> answers) {
    // 空题位由冻结问卷判定；已填写的题目不能含 null 选项。
    for (List<String> options : requireNonNull(answers, "answers")) {
      if (options != null && options.stream().anyMatch(Objects::isNull)) {
        throw DomainException.validation("request", "answers must not contain null options");
      }
    }
    return answers;
  }

  private static <T> T requireRequired(T value, String field) {
    if (value == null) {
      throw DomainException.validation("request", field + " must not be null");
    }
    return value;
  }

  /** 把审批请求映射为命令。操作者身份由调用方从认证上下文解析后显式传入，绝不读取请求体中的身份字段。 */
  public static TurnToolApprovalCommand toTurnToolApprovalCommand(
      String threadId, String toolInvocationId, HarnessToolApprovalDTO dto, Long actorId) {
    return new TurnToolApprovalCommand(
        actorId,
        parseId(dto == null ? null : dto.getControlId(), "controlId"),
        toToolApprovalCommand(threadId, toolInvocationId, dto));
  }

  public static ToolApprovalCommand toToolApprovalCommand(
      String threadId, String toolInvocationId, HarnessToolApprovalDTO dto) {
    requireNonNull(dto, "approvalDTO");
    ToolApprovalDecision parsed =
        switch (requireNonNull(dto.getDecision(), "decision")) {
          case ALLOW -> ToolApprovalDecision.ALLOWED;
          case DENY -> ToolApprovalDecision.DENIED;
        };
    return validation(
        "approval",
        () ->
            new ToolApprovalCommand(
                parseId(threadId, "threadId"),
                parseId(toolInvocationId, "toolInvocationId"),
                parsed,
                parseUuid(dto.getDecisionId(), "decisionId"),
                dto.getReason()));
  }

  public record TurnSubmission(
      Long threadId,
      UUID key,
      Long expectedHeadEntryId,
      Long agentId,
      ExecutionSelection modelOverride,
      Long controlId,
      AgentMessage message) {}

  public static TurnSubmission toTurnSubmission(
      String threadId, String key, HarnessTurnSubmissionDTO dto) {
    requireNonNull(dto, "turnSubmission");
    Long thread = parseId(threadId, "threadId");
    UUID requestKey = parseUuid(key, "Idempotency-Key");
    var message = new AgentMessage(AgentMessageRole.USER, toUserMessageContents(dto.contents()));
    if (dto.controlId() != null) {
      if (dto.expectedHeadEntryId() != null
          || dto.agentId() != null
          || dto.modelOverride() != null) {
        throw DomainException.validation("request", "An append must not include start fields");
      }
      return new TurnSubmission(
          thread, requestKey, null, null, null, parseId(dto.controlId(), "controlId"), message);
    }
    return new TurnSubmission(
        thread,
        requestKey,
        parseId(dto.expectedHeadEntryId(), "expectedHeadEntryId"),
        parseId(dto.agentId(), "agentId"),
        dto.modelOverride() == null ? null : toModelOverrideSelection(dto.modelOverride()),
        null,
        message);
  }

  /** Converts the request-only union into the canonical Driver settings stored by Turn Start. */
  private static ExecutionSelection toModelOverrideSelection(HarnessModelOverrideDTO dto) {
    return validation(
        "modelOverride",
        () ->
            switch (requireNonNull(dto, "modelOverride")) {
              case HarnessModelOverrideDTO.BuiltinDTO builtin -> BuiltinExecution.of(
                  parseId(builtin.modelId(), "modelOverride.modelId"), builtin.variant());
              case HarnessModelOverrideDTO.LocalDTO local -> {
                ObjectNode settings = JsonNodeFactory.instance.objectNode();
                if (local.model() != null) {
                  settings.put("model", requireText(local.model(), "modelOverride.model"));
                }
                if (local.effort() != null) {
                  settings.put("effort", requireText(local.effort(), "modelOverride.effort"));
                }
                if (settings.isEmpty()) {
                  throw DomainException.validation(
                      "modelOverride", "Local override must include model or effort");
                }
                yield new ExecutionSelection(
                    "local", StrictJson.standard().write(settings, "modelOverride"));
              }
            });
  }

  public static List<AgentMessageContent> toUserMessageContents(
      List<HarnessUserMessageContentDTO> contents) {
    List<HarnessUserMessageContentDTO> required = requireList(contents, "contents");
    if (required.isEmpty()) {
      throw DomainException.validation("request", "contents must not be empty");
    }
    List<AgentMessageContent> mapped = new ArrayList<>(required.size());
    for (int i = 0; i < required.size(); i++) {
      mapped.add(toUserMessageContent(required.get(i), i));
    }
    return List.copyOf(mapped);
  }

  private static AgentMessageContent toUserMessageContent(
      HarnessUserMessageContentDTO dto, int index) {
    String context = "contents[" + index + "]";
    return validation(
        "contents",
        () ->
            switch (dto) {
              case HarnessUserMessageContentDTO.TextDTO content -> new TextMessageContent(
                  requireText(content.text(), context + ".text"));
              case HarnessUserMessageContentDTO.AttachmentDTO
              content -> new AttachmentMessageContent(
                  parseId(content.uploadId(), context + ".uploadId"),
                  toImageTier(content.imageTier()));
              case HarnessUserMessageContentDTO.TempAttachmentDTO
              content -> new TempReceiptMessageContent(
                  parseId(content.receiptId(), context + ".receiptId"));
              case HarnessUserMessageContentDTO.ResourceDTO content -> ResourceMessageContent.media(
                  parseUuid(content.fileToken(), context + ".fileToken"),
                  requireText(content.name(), context + ".name"),
                  content.preview(),
                  toImageTier(content.imageTier()));
            });
  }

  /**
   * 解析 ATTACHMENT / RESOURCE 的图片输入档位：缺省保持 null，由命令接受边界按系统设置 {@code media.imageTier} 补齐；非图片媒体由
   * Platform 在权威 MIME 上收敛为 null。
   */
  private static @Nullable ImageInputTier toImageTier(@Nullable HarnessImageInputTier imageTier) {
    if (imageTier == null) {
      return null;
    }
    return switch (imageTier) {
      case P720 -> ImageInputTier.P720;
      case P1080 -> ImageInputTier.P1080;
      case ORIGINAL -> ImageInputTier.ORIGINAL;
    };
  }

  private static String requireText(String value, String field) {
    if (value == null || value.isBlank()) {
      throw DomainException.validation("request", field + " must not be blank");
    }
    return value;
  }

  private static boolean requireBoolean(Boolean value, String field) {
    if (value == null) {
      throw DomainException.validation("request", field + " must not be null");
    }
    return value;
  }

  private static <T> T requireNonNull(T value, String field) {
    if (value == null) {
      throw DomainException.validation("request", field + " must not be null");
    }
    return value;
  }

  private static <T> List<T> requireList(List<T> value, String field) {
    if (value == null) {
      throw DomainException.validation("request", field + " must not be null");
    }
    for (T element : value) {
      if (element == null) {
        throw DomainException.validation("request", field + " must not contain null elements");
      }
    }
    return List.copyOf(value);
  }

  private static UUID parseUuid(String value, String field) {
    try {
      return Uuids.parseCanonical(value, field);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation("request", error.getMessage(), error);
    }
  }

  private static long requireNonNegative(Long value, String field) {
    if (value == null) {
      throw DomainException.validation("request", field + " must not be null");
    }
    if (value < 0) {
      throw DomainException.validation("request", field + " must be non-negative");
    }
    return value;
  }

  /**
   * 客户端值构造的窄范围转换：只翻译 {@link IllegalArgumentException}，{@link DomainException} 原样透传。
   *
   * <p>包内共享给同样在构造单个客户端命令的 HTTP 控制器；绝不捕获 {@link NullPointerException}，也不包住领域动作。
   */
  static <T> T validation(String resource, Supplier<T> construction) {
    try {
      return construction.get();
    } catch (DomainException error) {
      throw error;
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(resource, error.getMessage(), error);
    }
  }
}
