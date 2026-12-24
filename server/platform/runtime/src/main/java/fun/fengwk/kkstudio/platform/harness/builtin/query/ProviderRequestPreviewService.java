package fun.fengwk.kkstudio.platform.harness.builtin.query;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/** Owner-scoped preview of a recorded output's input history. Never contacts the Provider. */
public final class ProviderRequestPreviewService {
  private final HarnessRuntime runtime;
  private final ModelRepository modelRepository;

  public ProviderRequestPreviewService(HarnessRuntime runtime, ModelRepository modelRepository) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.modelRepository = Objects.requireNonNull(modelRepository, "modelRepository");
  }

  public HarnessProviderRequestPreviewDTO previewHistorical(
      UUID actorId, UUID sessionId, UUID entryId) {
    EntryPath path = runtime.getSessionEntryPath(sessionId, entryId);
    var head = path.head();
    String modelName;
    if (head.payload() instanceof MessagePayload message
        && message.message().role() == AgentMessageRole.ASSISTANT
        && message.assistantMetadata() != null
        && message.assistantMetadata().nativeStep() == null) {
      modelName = currentModelName(message.assistantMetadata());
    } else if (head.payload() instanceof CompactionPayload compaction) {
      modelName = currentModelName(compaction.assistantMetadata());
    } else {
      throw DomainException.conflict(
          "REQUEST_PREVIEW_UNAVAILABLE", "Entry has no supported model request preview");
    }
    var prefix = new EntryPath(path.entries().subList(0, path.entries().size() - 1));
    var summary =
        VisibleHistory.requestSummary(prefix, actorId)
            .orElseThrow(
                () ->
                    DomainException.forbidden(
                        "REQUEST_PREVIEW_PRIVATE",
                        "Only the historical configuration owner may preview the request"));
    String body = summary.toString();
    var dto = new HarnessProviderRequestPreviewDTO();
    dto.setKind(HarnessProviderRequestPreviewDTO.Kind.HISTORICAL_REQUEST_PREVIEW);
    dto.setGeneratedAt(head.createdAt());
    dto.setModelName(modelName);
    dto.setBodyJson(body);
    dto.setBodyByteSize(body.getBytes(StandardCharsets.UTF_8).length);
    dto.setSourceHeadEntryId(prefix.head().id().toString());
    dto.setNotice(HarnessProviderRequestPreviewDTO.HISTORICAL_NOTICE);
    return dto;
  }

  private String currentModelName(AssistantMessageMetadata metadata) {
    if (metadata == null || metadata.model() == null) {
      return null;
    }
    try {
      FrozenModelIdentity identity = FrozenModelIdentity.decode(metadata.model().modelName());
      Model model = modelRepository.getById(identity.ownerUserId(), identity.assetId());
      return model == null ? null : model.name();
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }
}
