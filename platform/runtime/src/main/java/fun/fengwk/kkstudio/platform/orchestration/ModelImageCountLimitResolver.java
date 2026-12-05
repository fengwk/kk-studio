package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.model.limits.ImageRequestLimits;
import fun.fengwk.kkstudio.harness.model.limits.RequestLimitsPresets;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Resolves provider image-count limits from a trusted frozen Catalog Agent snapshot. */
@Component
public class ModelImageCountLimitResolver {

  private final ProviderRepository providerRepository;
  private final ObjectMapper objectMapper;

  public ModelImageCountLimitResolver(
      ProviderRepository providerRepository, ObjectMapper objectMapper) {
    this.providerRepository = Objects.requireNonNull(providerRepository, "providerRepository");
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
  }

  /**
   * Resolves the limit from the model identity frozen into the accepted turn. Legacy branch
   * settings contain only a mutable logical name, so they intentionally receive no
   * protocol-specific limit.
   */
  public Integer resolve(TurnIdentity identity) {
    Objects.requireNonNull(identity, "identity");
    return resolve(identity.agent());
  }

  /** Resolves the limit from a trusted frozen Agent snapshot, or null when it carries no model. */
  public Integer resolve(TurnIdentity.AgentSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    JsonNode root;
    try {
      root = objectMapper.readTree(snapshot.effectiveParameters());
    } catch (JacksonException error) {
      throw new IllegalStateException("frozen Agent parameters are invalid JSON", error);
    }
    JsonNode modelNode = root == null ? null : root.get("model");
    if (modelNode == null || modelNode.isNull()) {
      return null;
    }
    UUID ownerId = snapshot.ownerId();
    if (!ownerId.equals(uuid(modelNode.get("ownerId")))) {
      return null;
    }
    String kind = text(modelNode.get("kind"));
    if ("MODEL".equals(kind)) {
      return resolveModelLimit(ownerId, uuid(modelNode.get("providerId")));
    }
    if (!"GROUP".equals(kind)) {
      return null;
    }

    JsonNode members = modelNode.get("members");
    if (members == null || !members.isArray()) {
      return null;
    }
    List<Integer> limits = new ArrayList<>();
    for (JsonNode member : members) {
      UUID memberOwner = uuid(member.get("ownerId"));
      if (!ownerId.equals(memberOwner)) {
        continue;
      }
      Integer limit = resolveModelLimit(ownerId, uuid(member.get("providerId")));
      if (limit != null) {
        limits.add(limit);
      }
    }
    return limits.stream().min(Integer::compareTo).orElse(null);
  }

  /**
   * Mutable-name-only boundaries cannot establish model ownership or stable identity; they do not
   * perform Catalog lookups and return no protocol-specific limit.
   */
  public Integer resolveForModel(String modelName) {
    return null;
  }

  /** Legacy branch settings carry names only and intentionally have no protocol-specific limit. */
  public Integer resolve(BranchSettings branchSettings) {
    return null;
  }

  private Integer resolveModelLimit(UUID ownerId, UUID providerId) {
    Provider provider = providerRepository.getById(ownerId, providerId);
    if (provider == null
        || !ownerId.equals(provider.ownerUserId())
        || !providerId.equals(provider.id())
        || provider.baseUrl() == null
        || provider.baseUrl().isBlank()) {
      return null;
    }
    ImageRequestLimits limits =
        RequestLimitsPresets.resolve(provider.providerType(), provider.baseUrl()).image();
    return limits.maxCount();
  }

  private static String text(JsonNode node) {
    if (node == null || !node.isTextual()) {
      throw new IllegalStateException("frozen Agent model type is incomplete");
    }
    return node.asText();
  }

  private static UUID uuid(JsonNode node) {
    if (node == null || !node.isTextual()) {
      throw new IllegalStateException("frozen Agent model identity is incomplete");
    }
    try {
      return UUID.fromString(node.asText());
    } catch (IllegalArgumentException error) {
      throw new IllegalStateException("frozen Agent model identity is invalid", error);
    }
  }
}
