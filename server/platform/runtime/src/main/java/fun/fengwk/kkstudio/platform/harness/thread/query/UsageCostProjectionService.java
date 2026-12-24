package fun.fengwk.kkstudio.platform.harness.thread.query;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.ModelCost;
import fun.fengwk.kkstudio.harness.model.ModelPricing;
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
 * model ID recorded in the assistant metadata. Local steps use their recorded native cost instead,
 * marked estimated. It never writes historical data.
 */
@Component
public class UsageCostProjectionService {

  private final ModelRepository modelRepository;
  private final ModelRuntimeConfigParser modelConfigParser;

  public UsageCostProjectionService(
      ModelRepository modelRepository, ModelRuntimeConfigParser modelConfigParser) {
    this.modelRepository = Objects.requireNonNull(modelRepository, "modelRepository");
    this.modelConfigParser = Objects.requireNonNull(modelConfigParser, "modelConfigParser");
  }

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

  Map<UUID, HarnessUsageCostDTO> project(List<Entry> entries) {
    Objects.requireNonNull(entries, "entries");
    boolean hasTurnContext =
        entries.stream()
            .anyMatch(
                entry ->
                    entry.payload() instanceof TurnStartPayload
                        || entry.payload() instanceof TurnEndPayload);
    Map<FrozenModelIdentity, ModelPricing> pricingByModel = new HashMap<>();
    Map<UUID, HarnessUsageCostDTO> costs = new HashMap<>();
    String driver = null;
    for (Entry entry : entries) {
      if (entry.payload() instanceof TurnStartPayload turnStart) {
        driver = turnStart.identity() == null ? null : turnStart.identity().agent().driverId();
        continue;
      }
      AssistantMessageMetadata metadata = recordedMetadata(entry);
      if (metadata == null) {
        continue;
      }
      if (metadata.nativeStep() != null) {
        priceNative(metadata, entry.id(), costs);
        continue;
      }
      if (!hasTurnContext || "local".equals(driver)) {
        continue;
      }
      if (metadata.usage() == null) {
        continue;
      }
      if (metadata.model() == null) {
        if (driver != null) {
          throw new IllegalStateException(
              "assistant metadata is missing the actual model selection: entry=" + entry.id());
        }
        continue;
      }
      FrozenModelIdentity identity;
      try {
        identity = FrozenModelIdentity.decode(metadata.model().modelName());
      } catch (IllegalArgumentException invalidIdentity) {
        continue;
      }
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

  private static void priceNative(
      AssistantMessageMetadata metadata, UUID entryId, Map<UUID, HarnessUsageCostDTO> costs) {
    var nativeStep = metadata.nativeStep();
    if (nativeStep == null || nativeStep.costAmount() == null) {
      return;
    }
    var dto = new HarnessUsageCostDTO();
    dto.setAmount(nativeStep.costAmount().toPlainString());
    dto.setCurrency(nativeStep.costCurrency());
    dto.setEstimated(true);
    costs.put(entryId, dto);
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

  private static HarnessUsageCostDTO usageCost(ModelCost cost) {
    HarnessUsageCostDTO dto = new HarnessUsageCostDTO();
    dto.setEstimated(false);
    dto.setCurrency(cost.currency());
    dto.setAmount(cost.total().toPlainString());
    return dto;
  }
}
