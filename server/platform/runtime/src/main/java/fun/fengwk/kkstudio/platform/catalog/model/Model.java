package fun.fengwk.kkstudio.platform.catalog.model;

import lombok.Builder;

import java.time.Instant;
import java.util.List;

/** User-owned catalog resource with a stable identity and a mutable logical name. */
@Builder(toBuilder = true)
public record Model(
    Long id,
    Long ownerUserId,
    String name,
    ModelKind kind,
    Long providerId,
    String providerName,
    String modelId,
    String description,
    String configJson,
    String groupConfigJson,
    Long version,
    Instant createdAt,
    Instant updatedAt,
    List<ModelGroupMember> groupMembers) {

  public Model {
    groupMembers = groupMembers == null ? List.of() : List.copyOf(groupMembers);
  }
}
