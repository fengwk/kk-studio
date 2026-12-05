package fun.fengwk.kkstudio.platform.catalog.model;

import lombok.Builder;

import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** User-owned catalog resource with a stable identity and a mutable logical name. */
@Builder(toBuilder = true)
public record Model(
    UUID id,
    UUID ownerUserId,
    String name,
    ModelKind kind,
    UUID providerId,
    String providerName,
    String modelId,
    String description,
    String configJson,
    String groupConfigJson,
    Long version,
    Instant createdAt,
    Instant updatedAt,
    List<ModelGroupMemberDTO> groupMembers) {

  public Model {
    groupMembers = groupMembers == null ? List.of() : List.copyOf(groupMembers);
  }
}
