package fun.fengwk.kkstudio.platform.harness.builtin.query;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RequestSummaryMessage;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryMessageDTO;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Owner-scoped structural request summaries from visible history; never materializes a Provider
 * request.
 */
public final class RequestSummaryService {
  private final HarnessRuntime runtime;
  private final ModelRepository modelRepository;

  public RequestSummaryService(HarnessRuntime runtime, ModelRepository modelRepository) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.modelRepository = Objects.requireNonNull(modelRepository, "modelRepository");
  }

  public HarnessRequestSummaryDTO getThreadRequestSummary(UUID actorId, UUID threadId) {
    var path = runtime.getThreadHistory(threadId).path();
    HarnessRequestSummaryDTO dto = new HarnessRequestSummaryDTO();
    dto.setMessages(
        VisibleHistory.requestSummary(path, actorId)
            .map(RequestSummaryService::toMessageDtos)
            .orElse(null));
    return dto;
  }

  public HarnessProviderRequestPreviewDTO previewHistorical(
      UUID actorId, UUID sessionId, UUID entryId) {
    EntryPath path = runtime.getSessionEntryPath(sessionId, entryId);
    var head = path.head();
    UUID modelOwnerId = modelOwnerId(path);
    String modelName;
    if (head.payload() instanceof MessagePayload message
        && message.message().role() == AgentMessageRole.ASSISTANT
        && message.assistantMetadata() != null
        && message.assistantMetadata().nativeStep() == null) {
      modelName = currentModelName(modelOwnerId, message.assistantMetadata());
    } else if (head.payload() instanceof CompactionPayload compaction) {
      modelName = currentModelName(modelOwnerId, compaction.assistantMetadata());
    } else {
      throw DomainException.conflict(
          "REQUEST_PREVIEW_UNAVAILABLE", "Entry has no supported model request preview");
    }
    var prefix = new EntryPath(path.entries().subList(0, path.entries().size() - 1));
    List<RequestSummaryMessage> summary =
        VisibleHistory.requestSummary(prefix, actorId)
            .orElseThrow(
                () ->
                    DomainException.forbidden(
                        "REQUEST_PREVIEW_PRIVATE",
                        "Only the historical configuration owner may preview the request"));
    var dto = new HarnessProviderRequestPreviewDTO();
    dto.setRecordedAt(head.createdAt());
    dto.setModelName(modelName);
    dto.setSourceHeadEntryId(prefix.head().id().toString());
    dto.setMessages(toMessageDtos(summary));
    return dto;
  }

  private static List<HarnessRequestSummaryMessageDTO> toMessageDtos(
      List<RequestSummaryMessage> messages) {
    return messages.stream().map(RequestSummaryService::toMessageDto).toList();
  }

  private static HarnessRequestSummaryMessageDTO toMessageDto(RequestSummaryMessage message) {
    HarnessRequestSummaryMessageDTO dto = new HarnessRequestSummaryMessageDTO();
    dto.setRole(message.role());
    dto.setContentCount(message.contentCount());
    return dto;
  }

  private String currentModelName(UUID ownerUserId, AssistantMessageMetadata metadata) {
    if (ownerUserId == null || metadata == null || metadata.model() == null) {
      return null;
    }
    UUID modelId = Uuids.parseCanonical(metadata.model().modelRef(), "modelRef");
    Model model = modelRepository.getById(ownerUserId, modelId);
    return model == null ? null : model.name();
  }

  private static UUID modelOwnerId(EntryPath path) {
    for (int index = path.entries().size() - 1; index >= 0; index--) {
      if (path.entries().get(index).payload() instanceof TurnStartPayload start
          && start.identity() != null) {
        return start.identity().agent().ownerId();
      }
    }
    return null;
  }
}
