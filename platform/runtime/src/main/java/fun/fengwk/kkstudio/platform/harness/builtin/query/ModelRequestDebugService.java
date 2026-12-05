package fun.fengwk.kkstudio.platform.harness.builtin.query;

import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.builtin.query.BuiltinRequestQuery;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.configuration.AgentConfigCodec;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelSelectionDTO;
import fun.fengwk.kkstudio.platform.harness.thread.command.DatabaseTurnResolver;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Provides the non-sensitive public part of a model-request debug projection.
 *
 * <p>The legacy public signature has no authenticated actor. It therefore must not read Thread
 * state, Agent definitions, prompts, tools, or a frozen Provider request. A future owner-scoped
 * entry point can restore those projections after it receives and verifies actor identity.
 */
public final class ModelRequestDebugService {

  private final Clock clock;

  public ModelRequestDebugService(
      HarnessRuntime runtime,
      DatabaseTurnResolver turnResolver,
      AgentRepository agentRepository,
      AgentConfigCodec agentConfigCodec,
      BuiltinRequestQuery builtinRequests,
      Clock clock) {
    Objects.requireNonNull(runtime, "runtime");
    Objects.requireNonNull(turnResolver, "turnResolver");
    Objects.requireNonNull(agentRepository, "agentRepository");
    Objects.requireNonNull(agentConfigCodec, "agentConfigCodec");
    Objects.requireNonNull(builtinRequests, "builtinRequests");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Returns a safe projection without inspecting the requested Thread. */
  public HarnessModelRequestDebugDTO getModelRequestDebug(
      UUID threadId, ModelSelection model, String environmentName) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(model, "model");
    HarnessModelRequestDebugDTO dto = new HarnessModelRequestDebugDTO();
    dto.setKind(HarnessModelRequestDebugDTO.Kind.NEXT_REQUEST_PREVIEW);
    dto.setGeneratedAt(clock.instant());
    dto.setModel(modelSelection(model));
    dto.setEnvironmentName(environmentName);
    dto.setSystemInstruction("");
    dto.setTools(List.of());
    dto.setSubagents(List.of());
    dto.setCacheControl(null);
    dto.setPlanningError("ACTOR_REQUIRED");
    dto.setFrozenInvocation(null);
    return dto;
  }

  private static HarnessModelSelectionDTO modelSelection(ModelSelection selection) {
    HarnessModelSelectionDTO dto = new HarnessModelSelectionDTO();
    dto.setModelName(selection.modelName());
    dto.setVariant(selection.variant());
    return dto;
  }
}
