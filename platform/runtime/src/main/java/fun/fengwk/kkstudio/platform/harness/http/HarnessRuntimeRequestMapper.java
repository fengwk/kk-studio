package fun.fengwk.kkstudio.platform.harness.http;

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
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempReceiptMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.SetThreadYoloCommand;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessExecutionAbandonDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessImageInputTier;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelOverrideDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugRequestDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelSelectionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadYoloUpdateDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessToolApprovalDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessToolInputDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnSubmissionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** Harness Runtime HTTP 请求的严格解析与 DTO-to-domain 映射。 */
public final class HarnessRuntimeRequestMapper {

  private HarnessRuntimeRequestMapper() {}

  public static ManualCompactionTarget toManualCompactionTarget(
      String threadId, HarnessThreadCompactDTO dto) {
    requireNonNull(dto, "compactDTO");
    boolean idle = dto.expectedHeadEntryId() != null;
    boolean active = dto.turnId() != null;
    if (idle == active) {
      throw DomainException.validation(
          "request", "exactly one of expectedHeadEntryId or turnId is required");
    }
    return new ManualCompactionTarget(
        parseUuid(threadId, "threadId"),
        idle ? parseUuid(dto.expectedHeadEntryId(), "expectedHeadEntryId") : null,
        active ? parseUuid(dto.turnId(), "turnId") : null);
  }

  public record ManualCompactionTarget(
      UUID threadId, @Nullable UUID expectedHeadEntryId, @Nullable UUID turnId) {}

  public static TurnStopCommand toTurnStopCommand(
      String threadId, HarnessThreadStopDTO dto, UUID actorId) {
    requireNonNull(dto, "stopDTO");
    return new TurnStopCommand(
        parseUuid(threadId, "threadId"),
        actorId,
        parseUuid(dto.getTurnId(), "turnId"),
        parseUuid(dto.getStopRequestId(), "stopRequestId"),
        requireNonNegative(dto.getExpectedVersion(), "expectedVersion"));
  }

  public static StopCommand toStopCommand(String threadId, HarnessThreadStopDTO dto) {
    requireNonNull(dto, "stopDTO");
    return new StopCommand(
        parseUuid(threadId, "threadId"),
        parseUuid(dto.getStopRequestId(), "stopRequestId"),
        requireNonNegative(dto.getExpectedVersion(), "expectedVersion"));
  }

  /** 解析放弃退出确认目标；执行 id 与 Thread id 都是 canonical UUID，expectedVersion 是 non-negative bigint。 */
  public static AbandonExecutionTarget toAbandonExecutionTarget(
      String threadId, String executionId, HarnessExecutionAbandonDTO dto) {
    requireNonNull(dto, "abandonDTO");
    return new AbandonExecutionTarget(
        parseUuid(threadId, "threadId"),
        parseUuid(executionId, "executionId"),
        requireNonNegative(dto.getExpectedVersion(), "expectedVersion"));
  }

  /** 已校验的放弃退出确认目标。 */
  public record AbandonExecutionTarget(UUID threadId, UUID executionId, long expectedVersion) {}

  public static UUID toTurnYoloTurnId(HarnessThreadYoloUpdateDTO dto) {
    requireNonNull(dto, "yoloUpdateDTO");
    return dto.getTurnId() == null ? null : parseUuid(dto.getTurnId(), "turnId");
  }

  public static SetThreadYoloCommand toSetThreadYoloCommand(
      String threadId, HarnessThreadYoloUpdateDTO dto) {
    requireNonNull(dto, "yoloUpdateDTO");
    return new SetThreadYoloCommand(
        parseUuid(threadId, "threadId"), requireBoolean(dto.getYoloEnabled(), "yoloEnabled"));
  }

  public static TurnToolInputSubmissionCommand toTurnToolInputCommand(
      HarnessToolInputDTO dto, UUID threadId, UUID invocationId, UUID actorId) {
    requireNonNull(dto, "toolInputDTO");
    return validation(
        "toolInput",
        () ->
            switch (dto) {
              case HarnessToolInputDTO.Answer answer -> {
                requireRequired(answer.turnId(), "turnId");
                requireRequired(answer.questionId(), "questionId");
                if (!invocationId.equals(answer.questionId())) {
                  throw DomainException.validation(
                      "questionId", "questionId must equal toolInvocationId in the path");
                }
                yield new TurnToolInputSubmissionCommand(
                    threadId,
                    actorId,
                    answer.turnId(),
                    answer.questionId(),
                    requireRequired(answer.submissionId(), "submissionId"),
                    actorId.toString(),
                    false,
                    requireList(answer.answers(), "answers"));
              }
              case HarnessToolInputDTO.Decline decline -> new TurnToolInputSubmissionCommand(
                  threadId,
                  actorId,
                  requireRequired(decline.turnId(), "turnId"),
                  invocationId,
                  requireRequired(decline.submissionId(), "submissionId"),
                  actorId.toString(),
                  true,
                  List.of());
            });
  }

  private static <T> T requireRequired(T value, String field) {
    if (value == null) {
      throw DomainException.validation("request", field + " must not be null");
    }
    return value;
  }

  /** 把审批请求映射为命令。操作者身份由调用方从认证上下文解析后显式传入，绝不读取请求体中的身份字段。 */
  public static TurnToolApprovalCommand toTurnToolApprovalCommand(
      String threadId, String toolInvocationId, HarnessToolApprovalDTO dto, String actor) {
    return new TurnToolApprovalCommand(
        parseUuid(actor, "actor"),
        parseUuid(dto == null ? null : dto.getTurnId(), "turnId"),
        toToolApprovalCommand(threadId, toolInvocationId, dto, actor));
  }

  public static ToolApprovalCommand toToolApprovalCommand(
      String threadId, String toolInvocationId, HarnessToolApprovalDTO dto, String actor) {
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
                parseUuid(threadId, "threadId"),
                parseUuid(toolInvocationId, "toolInvocationId"),
                parsed,
                parseUuid(dto.getDecisionId(), "decisionId"),
                requireText(actor, "actor"),
                dto.getReason()));
  }

  record TurnSubmission(
      UUID threadId,
      UUID key,
      UUID expectedHeadEntryId,
      UUID agentId,
      ExecutionSelection modelOverride,
      UUID turnId,
      AgentMessage message) {}

  static TurnSubmission toTurnSubmission(
      String threadId, String key, HarnessTurnSubmissionDTO dto) {
    requireNonNull(dto, "turnSubmission");
    UUID thread = parseUuid(threadId, "threadId");
    UUID requestKey = parseUuid(key, "Idempotency-Key");
    var message = new AgentMessage(AgentMessageRole.USER, toUserMessageContents(dto.contents()));
    if (dto.turnId() != null) {
      if (dto.expectedHeadEntryId() != null
          || dto.agentId() != null
          || dto.modelOverride() != null) {
        throw DomainException.validation("request", "An append must not include start fields");
      }
      return new TurnSubmission(
          thread, requestKey, null, null, null, parseUuid(dto.turnId(), "turnId"), message);
    }
    return new TurnSubmission(
        thread,
        requestKey,
        parseUuid(dto.expectedHeadEntryId(), "expectedHeadEntryId"),
        parseUuid(dto.agentId(), "agentId"),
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
                  new ModelSelection(
                      requireText(builtin.modelName(), "modelOverride.modelName"),
                      builtin.variant()));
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

  private static ModelSelection toModelSelection(HarnessModelSelectionDTO dto) {
    requireNonNull(dto, "model");
    return validation(
        "model",
        () ->
            new ModelSelection(
                requireText(dto.getModelName(), "model.modelName"), dto.getVariant()));
  }

  /** Validates the draft dimensions without changing the diagnostic authorization. */
  public static ModelRequestDebugSelection toModelRequestDebugSelection(
      HarnessModelRequestDebugRequestDTO dto) {
    requireNonNull(dto, "modelRequestDebugRequest");
    String environment = dto.getEnvironmentName();
    return new ModelRequestDebugSelection(
        toModelSelection(dto.getModel()),
        environment == null ? null : EnvironmentService.validateName(environment));
  }

  /** Model Request Debug 的草稿选择：canonical model selection 与可空 Environment name。 */
  public record ModelRequestDebugSelection(ModelSelection model, String environmentName) {}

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
                  parseUuid(content.uploadId(), context + ".uploadId"),
                  toImageTier(content.imageTier(), context));
              case HarnessUserMessageContentDTO.TempAttachmentDTO
              content -> new TempReceiptMessageContent(
                  parseUuid(content.receiptId(), context + ".receiptId"));
              case HarnessUserMessageContentDTO.ResourceDTO content -> ResourceMessageContent.media(
                  parseUuid(content.blobId(), context + ".blobId"),
                  requireText(content.name(), context + ".name"),
                  content.preview(),
                  toImageTier(content.imageTier(), context));
            });
  }

  /**
   * 解析 ATTACHMENT / RESOURCE 的图片输入档位：缺省保持 null，由命令接受边界按系统设置 {@code media.imageTier} 补齐；非图片媒体由
   * Platform 在权威 MIME 上收敛为 null。
   */
  private static @Nullable ImageInputTier toImageTier(
      @Nullable HarnessImageInputTier imageTier, String context) {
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
