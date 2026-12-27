package fun.fengwk.kkstudio.platform.harness.builtin.query;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RequestSummaryMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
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
        VisibleHistory.requestSummary(path, identity -> identity.agent().ownerId().equals(actorId))
            .map(RequestSummaryService::toMessageDtos)
            .orElse(null));
    return dto;
  }

  public HarnessProviderRequestPreviewDTO previewHistorical(
      UUID actorId, UUID sessionId, UUID entryId) {
    EntryPath path = runtime.getSessionEntryPath(sessionId, entryId);
    var head = path.head();
    AssistantMessageMetadata metadata;
    if (head.payload() instanceof MessagePayload message
        && message.message().role() == AgentMessageRole.ASSISTANT
        && message.assistantMetadata() != null
        && message.assistantMetadata().nativeStep() == null) {
      metadata = message.assistantMetadata();
    } else if (head.payload() instanceof CompactionPayload compaction) {
      metadata = compaction.assistantMetadata();
    } else {
      throw DomainException.conflict(
          "REQUEST_PREVIEW_UNAVAILABLE", "Entry has no supported model request preview");
    }
    var prefix = new EntryPath(path.entries().subList(0, path.entries().size() - 1));
    List<RequestSummaryMessage> summary =
        VisibleHistory.requestSummary(
                prefix, identity -> identity.agent().ownerId().equals(actorId))
            .orElseThrow(
                () ->
                    DomainException.forbidden(
                        "REQUEST_PREVIEW_PRIVATE",
                        "Only the historical configuration owner may preview the request"));
    var dto = new HarnessProviderRequestPreviewDTO();
    dto.setRecordedAt(head.createdAt());
    dto.setModelName(currentModelName(metadata));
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

  private String currentModelName(AssistantMessageMetadata metadata) {
    if (metadata == null || metadata.model() == null) {
      return null;
    }
    FrozenModelIdentity identity = FrozenModelIdentity.decode(metadata.model().modelName());
    Model model = modelRepository.getById(identity.ownerUserId(), identity.assetId());
    return model == null ? null : model.name();
  }
}
