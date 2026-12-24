package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.local.LocalHistoryHandoff;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.PreparedPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnJournal.Prepared;
import fun.fengwk.kkstudio.platform.temp.HistoryTempMaterializer;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.util.ArrayList;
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
  public Prepared<PreparedPlan> prepare(
      Execution execution,
      LocalTurnPlan plan,
      UUID cut,
      String summary,
      List<LocalTurnPlan.Input> history) {
    if (plan.compact()) {
      return new Prepared<>(
          new PreparedPlan(plan, new Input("", List.of()), null, List.of()), List.of());
    }
    var user = input(execution, plan.inputs());
    if (cut == null) {
      return new Prepared<>(new PreparedPlan(plan, user.value(), null, List.of()), user.sources());
    }
    boolean reuse = !plan.nativeSessionId().isEmpty();
    String path;
    try {
      path =
          historyTemp
              .publishHandoff(
                  new TempExecutionTarget(
                      execution.actor(),
                      execution.space(),
                      execution.session(),
                      execution.environment(),
                      execution.cwd()),
                  cut)
              .path();
    } catch (DomainException failure) {
      if (!"TEMP_PUBLISH_REJECTED".equals(failure.reason())) {
        throw failure;
      }
      if (!reuse) {
        return null;
      }
      return new Prepared<>(
          new PreparedPlan(context(plan, plan.freshSessionPrefix()), user.value(), null, List.of()),
          user.sources());
    }
    var attachments = input(execution, history);
    String handoff = LocalHistoryHandoff.context(summary) + "\n" + attachments.value().text();
    var sources = new ArrayList<>(user.sources());
    sources.addAll(attachments.sources());
    return new Prepared<>(
        new PreparedPlan(
            context(plan, append(plan.freshSessionPrefix(), handoff)),
            user.value(),
            path,
            attachments.value().entries()),
        List.copyOf(sources));
  }

  @Override
  public Prepared<Input> input(Execution execution, List<LocalTurnPlan.Input> parts) {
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

  private static LocalTurnPlan context(LocalTurnPlan plan, String prefix) {
    return new LocalTurnPlan(
        plan.runtime(),
        plan.model(),
        plan.effort(),
        plan.nativeAgent(),
        plan.launchArgs(),
        plan.cwd(),
        plan.nativeSessionId(),
        prefix,
        plan.appendSystemPrompt(),
        plan.inputs(),
        plan.compact());
  }

  private static String append(String base, String handoff) {
    return base.isEmpty() ? handoff : base + "\n\n" + handoff;
  }
}
