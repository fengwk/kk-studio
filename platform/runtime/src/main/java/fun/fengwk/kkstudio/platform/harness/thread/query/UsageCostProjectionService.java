package fun.fengwk.kkstudio.platform.harness.thread.query;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.model.ModelCost;
import fun.fengwk.kkstudio.harness.model.ModelPricing;
import fun.fengwk.kkstudio.platform.catalog.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUsageCostDTO;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Read-time cost projection: current pricing is calculated from durable usage metadata and the
 * trusted owner/model identity frozen into the corresponding turn. It never writes historical data.
 */
@Component
public class UsageCostProjectionService {

  private static final ObjectMapper JSON = JsonMapper.builder().build();

  private final ModelRepository modelRepository;
  private final ModelRuntimeConfigParser modelConfigParser;

  public UsageCostProjectionService(
      ModelRepository modelRepository, ModelRuntimeConfigParser modelConfigParser) {
    this.modelRepository = Objects.requireNonNull(modelRepository, "modelRepository");
    this.modelConfigParser = Objects.requireNonNull(modelConfigParser, "modelConfigParser");
  }

  /**
   * Projects costs for entries in the slice. An incremental slice with no TURN_START uses the open
   * turn at the head or the turn referenced by its TURN_END, if available. Otherwise only
   * TURN_START entries in the slice supply turn identity.
   */
  public Map<UUID, HarnessUsageCostDTO> project(EntrySlice slice, EntryCurrentState state) {
    List<Entry> entries = slice.entries();
    if (slice.baseEntryId() != null && !entries.isEmpty()) {
      Entry turnStart = state.openTurnStart().orElse(state.referencedTurnStartEntry());
      if (turnStart != null
          && entries.stream().noneMatch(entry -> entry.payload() instanceof TurnStartPayload)) {
        List<Entry> contextualEntries = new ArrayList<>(entries.size() + 1);
        contextualEntries.add(turnStart);
        contextualEntries.addAll(entries);
        return project(contextualEntries);
      }
    }
    return project(entries);
  }

  /**
   * Returns an immutable map of priced entries. Entries without a frozen turn identity and Local
   * turns are neither priced nor validated; builtin metadata must name the actual model.
   */
  Map<UUID, HarnessUsageCostDTO> project(List<Entry> entries) {
    Objects.requireNonNull(entries, "entries");
    Map<ModelIdentity, ModelPricing> pricingByModel = new HashMap<>();
    Map<ModelIdentity, Model> modelsByIdentity = new HashMap<>();
    Map<UUID, HarnessUsageCostDTO> costs = new HashMap<>();
    TurnIdentity.AgentSnapshot turnSnapshot = null;
    for (Entry entry : entries) {
      if (entry.payload() instanceof TurnStartPayload turnStart) {
        TurnIdentity identity = turnStart.identity();
        turnSnapshot = identity == null ? null : identity.agent();
        continue;
      }
      if (turnSnapshot == null) {
        // Old or partial history slices without the frozen turn identity cannot safely resolve a
        // mutable logical model name to a user-owned Catalog resource.
        continue;
      }
      // The Local CLI owns its model and billing; there is no trusted Catalog selection.
      if ("local".equals(turnSnapshot.driverId())) {
        continue;
      }
      AssistantMessageMetadata metadata = recordedMetadata(entry);
      if (metadata == null) {
        continue;
      }
      if (metadata.model() == null) {
        throw new IllegalStateException(
            "assistant metadata is missing the actual model selection: entry=" + entry.id());
      }
      ModelIdentity identity =
          modelIdentity(turnSnapshot, metadata.model().modelName(), modelsByIdentity);
      if (identity == null) {
        continue;
      }
      ModelPricing pricing = pricing(identity, pricingByModel, modelsByIdentity);
      if (pricing == null) {
        continue;
      }
      ModelCost cost =
          ModelCost.calculate(
              pricing, metadata.usage(), metadata.requestedAt(), metadata.responseServiceTier());
      if (cost != null) {
        costs.put(entry.id(), usageCost(cost));
      }
    }
    return Map.copyOf(costs);
  }

  private static AssistantMessageMetadata recordedMetadata(Entry entry) {
    if (entry.payload() instanceof MessagePayload message && message.assistantMetadata() != null) {
      return message.assistantMetadata();
    }
    if (entry.payload() instanceof CompactionPayload compaction
        && compaction.assistantMetadata() != null) {
      return compaction.assistantMetadata();
    }
    return null;
  }

  /**
   * Resolves the actual single-model ID from the serialized Catalog snapshot, never by an unscoped
   * or mutable-name-only lookup. Group member IDs are owner-scoped before inspecting the current
   * row name to associate the reported member selection.
   */
  private ModelIdentity modelIdentity(
      TurnIdentity.AgentSnapshot snapshot,
      String executedModelName,
      Map<ModelIdentity, Model> modelsByIdentity) {
    JsonNode parameters;
    try {
      parameters = JSON.readTree(snapshot.effectiveParameters());
    } catch (JacksonException error) {
      throw new IllegalStateException("frozen Agent parameters are invalid JSON", error);
    }
    JsonNode modelNode = parameters == null ? null : parameters.get("model");
    if (modelNode == null || modelNode.isNull()) {
      return null;
    }
    UUID ownerId = snapshot.ownerId();
    if (!ownerId.equals(uuid(modelNode.get("ownerId")))) {
      return null;
    }
    try {
      FrozenModelIdentity encoded = FrozenModelIdentity.decode(executedModelName);
      if (!ownerId.equals(encoded.ownerUserId())
          || !containsFrozenModel(modelNode, ownerId, encoded.assetId())) {
        return null;
      }
      return new ModelIdentity(encoded.ownerUserId(), encoded.assetId());
    } catch (IllegalArgumentException legacyName) {
      // Older durable selections store a logical name; bind them only to the model IDs in this
      // trusted snapshot, never to an unscoped name lookup.
    }
    String frozenName = text(modelNode.get("name"));
    if (executedModelName.equals(frozenName)) {
      return new ModelIdentity(ownerId, uuid(modelNode.get("id")));
    }
    JsonNode members = modelNode.get("members");
    if (members == null || !members.isArray()) {
      return null;
    }
    for (JsonNode member : members) {
      UUID memberOwner = uuid(member.get("ownerId"));
      if (!ownerId.equals(memberOwner)) {
        continue;
      }
      UUID memberId = uuid(member.get("modelId"));
      ModelIdentity identity = new ModelIdentity(ownerId, memberId);
      Model model = model(identity, modelsByIdentity);
      if (model != null
          && model.kind() == ModelKind.MODEL
          && executedModelName.equals(text(member.get("name")))) {
        return identity;
      }
    }
    return null;
  }

  private static boolean containsFrozenModel(JsonNode modelNode, UUID ownerId, UUID modelId) {
    if (modelId.equals(uuid(modelNode.get("id")))) {
      return true;
    }
    JsonNode members = modelNode.get("members");
    if (members == null || !members.isArray()) {
      return false;
    }
    for (JsonNode member : members) {
      if (ownerId.equals(uuid(member.get("ownerId")))
          && modelId.equals(uuid(member.get("modelId")))) {
        return true;
      }
    }
    return false;
  }

  private ModelPricing pricing(
      ModelIdentity identity,
      Map<ModelIdentity, ModelPricing> pricingByModel,
      Map<ModelIdentity, Model> modelsByIdentity) {
    if (pricingByModel.containsKey(identity)) {
      return pricingByModel.get(identity);
    }
    Model model = model(identity, modelsByIdentity);
    ModelPricing pricing =
        model == null || model.kind() != ModelKind.MODEL
            ? null
            : modelConfigParser.parse(model.configJson()).pricing();
    pricingByModel.put(identity, pricing);
    return pricing;
  }

  private Model model(ModelIdentity identity, Map<ModelIdentity, Model> modelsByIdentity) {
    if (modelsByIdentity.containsKey(identity)) {
      return modelsByIdentity.get(identity);
    }
    Model model = modelRepository.getById(identity.ownerId(), identity.modelId());
    if (model != null
        && (!identity.ownerId().equals(model.ownerUserId())
            || !identity.modelId().equals(model.id()))) {
      model = null;
    }
    modelsByIdentity.put(identity, model);
    return model;
  }

  private static String text(JsonNode node) {
    return node != null && node.isTextual() ? node.asText() : null;
  }

  private static UUID uuid(JsonNode node) {
    String value = text(node);
    if (value == null) {
      throw new IllegalStateException("frozen model identity is incomplete");
    }
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException error) {
      throw new IllegalStateException("frozen model identity is invalid", error);
    }
  }

  private static HarnessUsageCostDTO usageCost(ModelCost cost) {
    HarnessUsageCostDTO dto = new HarnessUsageCostDTO();
    dto.setCurrency(cost.currency());
    dto.setAmount(cost.total().toPlainString());
    return dto;
  }

  private record ModelIdentity(UUID ownerId, UUID modelId) {}
}
