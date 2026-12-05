package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.harness.task.BuiltinHostPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.orchestration.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;

import java.util.Objects;
import java.util.UUID;

/** Takes all product locks before the Harness admission and attachment transaction. */
@Service
public class HarnessTurnSubmissionService {
  private final HarnessRuntime runtime;
  private final HarnessTurnAuthorization authorization;
  private final SessionInitialSettings settings;
  private final HarnessCommandAcceptanceOrchestrator acceptance;
  private final ModelImageCountLimitResolver imageLimits;
  private final TransactionTemplate writes;
  private final BuiltinHostPreparation host;
  private final LocalTurnPreparation localTurns;
  private final TurnStartProbe startProbe;

  private record Selection(Grant grant, AgentSnapshot snapshot) {}

  private record Probe(Selection selection, TurnReceipt replay) {}

  public HarnessTurnSubmissionService(
      HarnessRuntime runtime,
      HarnessTurnAuthorization authorization,
      SessionInitialSettings settings,
      HarnessCommandAcceptanceOrchestrator acceptance,
      ModelImageCountLimitResolver imageLimits,
      PlatformTransactionManager transactions,
      BuiltinHostPreparation host,
      LocalTurnPreparation localTurns,
      TurnStartProbe startProbe) {
    this.runtime = runtime;
    this.authorization = authorization;
    this.settings = settings;
    this.acceptance = acceptance;
    this.imageLimits = imageLimits;
    this.host = host;
    this.localTurns = localTurns;
    this.startProbe = startProbe;
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public TurnReceipt submit(UUID actorId, HarnessRuntimeRequestMapper.TurnSubmission input) {
    if (input.turnId() != null) {
      var append =
          new TurnCommand.Append(
              input.threadId(), actorId, input.key(), input.turnId(), input.message());
      var target =
          runtime
              .findActiveTurn(input.threadId())
              .filter(turn -> turn.turnId().equals(input.turnId()))
              .or(() -> runtime.findAcceptedAppendAuthorization(append))
              .orElseThrow(
                  () -> DomainException.conflict("TURN_TARGET_INACTIVE", "Turn is not active"));
      return Objects.requireNonNull(
          writes.execute(
              status -> {
                authorization.lockActive(actorId, input.threadId(), target);
                return acceptance.submitTurn(append, imageLimits.resolve(target), target);
              }));
    }
    return start(actorId, input);
  }

  private TurnReceipt start(UUID actorId, HarnessRuntimeRequestMapper.TurnSubmission input) {
    Probe probe =
        Objects.requireNonNull(
            writes.execute(
                status -> {
                  Selection selection = select(actorId, input);
                  boolean replay =
                      startProbe.replayOrCheckHead(
                          input.threadId(), input.key(), input.expectedHeadEntryId());
                  return new Probe(
                      selection,
                      replay ? accept(actorId, input, selection, selection.snapshot()) : null);
                }));
    if (probe.replay() != null) {
      return probe.replay();
    }
    var selection = probe.selection();
    var prepared = localTurns.prepare(
        host.prepare(selection.snapshot(), selection.grant().placement()),
        selection.grant().placement(), input.threadId(), actorId);
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              Selection current = select(actorId, input);
              if (!selection.grant().equals(current.grant())) {
                throw DomainException.conflict(
                    "TURN_AUTHORIZATION_CHANGED", "Turn authorization or placement changed");
              }
              if (!selection.snapshot().equals(current.snapshot())) {
                throw DomainException.conflict(
                    "TURN_SELECTION_CHANGED", "Agent or model selection changed");
              }
              // Harness repeats the head and busy checks while holding the execution-root lock.
              return accept(actorId, input, current, prepared);
            }));
  }

  private Selection select(UUID actorId, HarnessRuntimeRequestMapper.TurnSubmission input) {
    Grant grant = authorization.lockStart(actorId, input.threadId(), input.agentId());
    if (input.modelOverride() != null && !grant.agentOwnerId().equals(actorId)) {
      throw DomainException.validation("modelOverride", "A shared Agent cannot be overridden");
    }
    return new Selection(
        grant, settings.resolve(input.agentId(), grant.agentOwnerId(), input.modelOverride()));
  }

  private TurnReceipt accept(
      UUID actorId,
      HarnessRuntimeRequestMapper.TurnSubmission input,
      Selection selection,
      AgentSnapshot snapshot) {
    return acceptance.submitTurn(
        new TurnCommand.Start(
            input.threadId(),
            actorId,
            input.key(),
            input.expectedHeadEntryId(),
            input.agentId(),
            input.modelOverride(),
            input.message(),
            snapshot,
            selection.grant().placement(),
            selection.grant().authorizationSource()),
        imageLimits.resolve(snapshot),
        null);
  }
}
