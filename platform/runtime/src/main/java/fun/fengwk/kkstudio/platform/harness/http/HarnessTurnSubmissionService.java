package fun.fengwk.kkstudio.platform.harness.http;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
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
  private final TurnPreparation turnPreparation;
  private final TurnStartProbe startProbe;

  private record QualifiedAgent(Grant grant, AgentSnapshot snapshot) {}

  private record Probe(TurnPreparation.Selection selection, @Nullable TurnReceipt replay) {}

  public HarnessTurnSubmissionService(
      HarnessRuntime runtime,
      HarnessTurnAuthorization authorization,
      SessionInitialSettings settings,
      HarnessCommandAcceptanceOrchestrator acceptance,
      ModelImageCountLimitResolver imageLimits,
      PlatformTransactionManager transactions,
      TurnPreparation turnPreparation,
      TurnStartProbe startProbe) {
    this.runtime = runtime;
    this.authorization = authorization;
    this.settings = settings;
    this.acceptance = acceptance;
    this.imageLimits = imageLimits;
    this.turnPreparation = turnPreparation;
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
                  var selection = selectMessage(actorId, input);
                  boolean replay =
                      startProbe.replayOrCheckHead(
                          input.threadId(), input.key(), input.expectedHeadEntryId());
                  return new Probe(
                      selection,
                      replay ? accept(actorId, input, selection, selection.agent()) : null);
                }));
    if (probe.replay() != null) {
      return probe.replay();
    }
    var selection = probe.selection();
    var prepared = turnPreparation.prepare(selection);
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var current = selectMessage(actorId, input);
              AgentSnapshot frozen = turnPreparation.freeze(prepared, current);
              // Harness repeats the head and busy checks while holding the execution-root lock.
              return accept(actorId, input, current, frozen);
            }));
  }

  /** Idle compaction qualifies as a new execution, independently of the history's Actor. */
  CompactThreadResult compactIdle(UUID actorId, UUID threadId, UUID expectedHead) {
    UUID agentId =
        runtime
            .getManualCompactionAgentId(threadId)
            .orElseThrow(
                () ->
                    DomainException.conflict(
                        "MANUAL_COMPACTION_UNAVAILABLE", "no prior executable Agent is available"));
    var selected =
        Objects.requireNonNull(
            writes.execute(status -> selectCompaction(actorId, threadId, expectedHead, agentId)));
    var prepared = turnPreparation.prepare(selected);
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var current = selectCompaction(actorId, threadId, expectedHead, agentId);
              AgentSnapshot frozen = turnPreparation.freeze(prepared, current);
              return runtime.compactThread(
                  new CompactThreadCommand.Idle(
                      threadId,
                      actorId,
                      expectedHead,
                      frozen,
                      current.placement(),
                      current.authorizationSource()));
            }));
  }

  private TurnPreparation.Selection selectCompaction(
      UUID actorId, UUID threadId, UUID expectedHead, UUID agentId) {
    var qualified = qualify(actorId, threadId, agentId, null);
    runtime.checkManualCompactionStart(threadId, expectedHead, qualified.snapshot());
    return select(TurnPreparation.Purpose.COMPACTION, actorId, threadId, qualified);
  }

  private TurnPreparation.Selection selectMessage(
      UUID actorId, HarnessRuntimeRequestMapper.TurnSubmission input) {
    return select(
        TurnPreparation.Purpose.MESSAGE,
        actorId,
        input.threadId(),
        qualify(actorId, input.threadId(), input.agentId(), input.modelOverride()));
  }

  private QualifiedAgent qualify(
      UUID actorId, UUID threadId, UUID agentId, @Nullable ExecutionSelection modelOverride) {
    Grant grant = authorization.lockStart(actorId, threadId, agentId);
    if (modelOverride != null && !grant.agentOwnerId().equals(actorId)) {
      throw DomainException.validation("modelOverride", "A shared Agent cannot be overridden");
    }
    return new QualifiedAgent(
        grant, settings.resolve(agentId, grant.agentOwnerId(), modelOverride));
  }

  private TurnPreparation.Selection select(
      TurnPreparation.Purpose purpose, UUID actorId, UUID threadId, QualifiedAgent qualified) {
    UUID sessionId =
        runtime.findThreadSessionId(threadId).orElseThrow(() -> DomainException.notFound("thread"));
    return turnPreparation.select(
        purpose,
        actorId,
        new TurnPreparation.Target(sessionId, threadId),
        qualified.grant().authorizationSource(),
        qualified.grant().placement(),
        qualified.snapshot());
  }

  private TurnReceipt accept(
      UUID actorId,
      HarnessRuntimeRequestMapper.TurnSubmission input,
      TurnPreparation.Selection selection,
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
            selection.placement(),
            selection.authorizationSource()),
        imageLimits.resolve(snapshot),
        null);
  }
}
