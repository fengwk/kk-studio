package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.model.limits.ImageRequestLimits;
import fun.fengwk.kkstudio.harness.model.provider.RequestLimitsPresets;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Resolves provider image-count limits from the current Agent model selection. */
@Component
public class ModelImageCountLimitResolver {

  private final ProviderRepository providerRepository;
  private final AgentAccessQuery access;

  public ModelImageCountLimitResolver(
      ProviderRepository providerRepository, AgentAccessQuery access) {
    this.providerRepository = Objects.requireNonNull(providerRepository, "providerRepository");
    this.access = Objects.requireNonNull(access, "access");
  }

  public Integer resolve(AgentRuntime agent) {
    Objects.requireNonNull(agent, "agent");
    Model model = agent.model();
    if (model == null) {
      return null;
    }
    UUID ownerId = agent.ownerId();
    if (!ownerId.equals(model.ownerUserId())) {
      return null;
    }
    if (model.kind() == ModelKind.MODEL) {
      return resolveModelLimit(ownerId, model.providerId());
    }
    List<Integer> limits = new ArrayList<>();
    for (var member : access.groupMemberReferences(ownerId, model.id())) {
      Integer limit = resolveModelLimit(ownerId, member.providerId());
      if (limit != null) {
        limits.add(limit);
      }
    }
    return limits.stream().min(Integer::compareTo).orElse(null);
  }

  private Integer resolveModelLimit(UUID ownerId, UUID providerId) {
    if (providerId == null) {
      return null;
    }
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
}
