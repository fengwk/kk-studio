package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.local.LocalHistoryHandoff;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.PreparedPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.harness.HistoryTempMaterializer;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;

import java.util.List;
import java.util.UUID;

/** Prepares host dependencies between the journal's two short authorization transactions. */
@Component
public final class LocalLaunchPreparation implements PostgresqlLocalTurnJournal.Preparation {
  private final HarnessTurnAuthorization authorization;
  private final LocalInputMaterializer inputs;
  private final HistoryTempMaterializer historyTemp;

  LocalLaunchPreparation(
      HarnessTurnAuthorization authorization,
      LocalInputMaterializer inputs,
      HistoryTempMaterializer historyTemp) {
    this.authorization = authorization;
    this.inputs = inputs;
    this.historyTemp = historyTemp;
  }

  @Override
  public PreparedPlan prepare(
      Execution execution,
      LocalTurnPlan plan,
      UUID cut,
      String summary,
      List<LocalTurnPlan.Input> history) {
    Input input = input(execution, plan.inputs());
    if (cut == null) {
      return new PreparedPlan(plan, input, null, List.of());
    }
    boolean reuse = !plan.nativeSessionId().isEmpty();
    String path;
    try {
      path = historyTemp.publishHandoff(execution, cut).path();
    } catch (DomainException failure) {
      if (!reuse || !"TEMP_PUBLISH_REJECTED".equals(failure.reason())) {
        throw failure;
      }
      return new PreparedPlan(context(plan, plan.injectedContext(), ""), input, null, List.of());
    }
    Input attachments = input(execution, history);
    String handoff = LocalHistoryHandoff.context(summary, path) + "\n" + attachments.text();
    return new PreparedPlan(
        context(
            plan,
            reuse ? plan.injectedContext() : append(plan.injectedContext(), handoff),
            reuse ? append(plan.freshSessionContext(), handoff) : ""),
        input,
        path,
        attachments.entries());
  }

  @Override
  public Input input(Execution execution, List<LocalTurnPlan.Input> parts) {
    return inputs.materialize(execution, parts);
  }

  @Override
  public void lockAuthorization(TurnIdentity identity, UUID rootThreadId) {
    authorization.lockActive(identity.actorId(), rootThreadId, identity);
  }

  @Override
  public boolean authorizedReferences(Execution execution, List<LocalTurnPlan.Input> parts) {
    return inputs.ownsResources(execution, parts);
  }

  private static LocalTurnPlan context(LocalTurnPlan plan, String injected, String fresh) {
    return new LocalTurnPlan(
        plan.runtime(),
        plan.model(),
        plan.effort(),
        plan.nativeAgent(),
        plan.launchArgs(),
        plan.cwd(),
        plan.nativeSessionId(),
        injected,
        fresh,
        plan.inputs());
  }

  private static String append(String base, String handoff) {
    return base.isEmpty() ? handoff : base + "\n\n" + handoff;
  }
}
