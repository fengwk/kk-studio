package fun.fengwk.kkstudio.platform.harness.builtin.query;

import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelSelectionDTO;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Read-only, owner-scoped structural diagnostics. Does not materialize a Provider request. */
public final class ModelRequestDebugService {
  private final HarnessRuntime runtime;
  private final Clock clock;

  public ModelRequestDebugService(HarnessRuntime runtime, Clock clock) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public HarnessModelRequestDebugDTO getModelRequestDebug(
      UUID actorId, UUID threadId, ModelSelection model, String environmentName) {
    var path = runtime.getThreadHistory(threadId).path();
    var summary = VisibleHistory.requestSummary(path, actorId);
    HarnessModelRequestDebugDTO dto = new HarnessModelRequestDebugDTO();
    dto.setKind(HarnessModelRequestDebugDTO.Kind.NEXT_REQUEST_PREVIEW);
    dto.setGeneratedAt(clock.instant());
    HarnessModelSelectionDTO selection = new HarnessModelSelectionDTO();
    selection.setModelName(model.modelName());
    selection.setVariant(model.variant());
    dto.setModel(selection);
    dto.setEnvironmentName(environmentName);
    dto.setSystemInstruction("");
    dto.setTools(List.of());
    dto.setSubagents(List.of());
    dto.setPlanningError(summary.isEmpty() ? "REQUEST_PREVIEW_UNAVAILABLE" : null);
    dto.setHistorySummary(summary.orElse(null));
    return dto;
  }
}
