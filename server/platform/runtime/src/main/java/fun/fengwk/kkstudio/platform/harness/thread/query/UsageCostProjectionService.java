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
 * trusted owner/model identity frozen into the corresponding turn. Local steps use their recorded
 * native cost instead, marked estimated. It never writes historical data.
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
   * Returns an immutable map of priced entries. Local steps without native cost and entries without
   * a frozen turn identity remain unpriced; builtin metadata must name the actual model.
   */
  Map<UUID, HarnessUsageCostDTO> project(List<Entry> entries) {
    Objects.requireNonNull(entries, "entries");
    Map<FrozenModelIdentity, ModelPricing> pricingByModel = new HashMap<>();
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
      AssistantMessageMetadata metadata = recordedMetadata(entry);
      if (metadata == null) {
        continue;
      }
      if ("local".equals(turnSnapshot.driverId())) {
        var nativeStep = metadata.nativeStep();
        if (nativeStep != null && nativeStep.costAmount() != null) {
          var dto = new HarnessUsageCostDTO();
          dto.setAmount(nativeStep.costAmount().toPlainString());
          dto.setCurrency(nativeStep.costCurrency());
          dto.setEstimated(true);
          costs.put(entry.id(), dto);
        }
        continue;
      }
      if (metadata.usage() == null) {
        continue;
      }
      if (metadata.model() == null) {
        throw new IllegalStateException(
            "assistant metadata is missing the actual model selection: entry=" + entry.id());
      }
      FrozenModelIdentity identity = modelIdentity(turnSnapshot, metadata.model().modelName());
      if (identity == null) {
        continue;
      }
      // Cache misses too: a deleted or unpriced asset needs only one lookup per projection.
      if (!pricingByModel.containsKey(identity)) {
        pricingByModel.put(identity, pricing(identity));
      }
      ModelPricing pricing = pricingByModel.get(identity);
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

  private static FrozenModelIdentity modelIdentity(
      TurnIdentity.AgentSnapshot snapshot, String executedModelName) {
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
    FrozenModelIdentity identity;
    try {
      identity = FrozenModelIdentity.decode(executedModelName);
    } catch (IllegalArgumentException invalidIdentity) {
      return null;
    }
    if (!ownerId.equals(identity.ownerUserId())) {
      return null;
    }
    String kind = text(modelNode.get("kind"));
    if (ModelKind.MODEL.name().equals(kind)) {
      return identity.assetId().equals(uuid(modelNode.get("id"))) ? identity : null;
    }
    JsonNode members = modelNode.get("members");
    if (!ModelKind.GROUP.name().equals(kind) || members == null || !members.isArray()) {
      return null;
    }
    for (JsonNode member : members) {
      if (ownerId.equals(uuid(member.get("ownerId")))
          && identity.assetId().equals(uuid(member.get("modelId")))) {
        return identity;
      }
    }
    return null;
  }

  private ModelPricing pricing(FrozenModelIdentity identity) {
    Model model = modelRepository.getById(identity.ownerUserId(), identity.assetId());
    if (model == null
        || model.kind() != ModelKind.MODEL
        || !identity.ownerUserId().equals(model.ownerUserId())
        || !identity.assetId().equals(model.id())) {
      return null;
    }
    return modelConfigParser.parse(model.configJson()).pricing();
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
    dto.setEstimated(false);
    dto.setCurrency(cost.currency());
    dto.setAmount(cost.total().toPlainString());
    return dto;
  }
}
