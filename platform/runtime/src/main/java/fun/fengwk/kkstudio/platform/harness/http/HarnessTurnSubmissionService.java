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
import fun.fengwk.kkstudio.platform.catalog.definition.CatalogAgentSnapshotAdapter;
import fun.fengwk.kkstudio.platform.harness.local.LocalCompactionTarget;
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
  private final CatalogAgentSnapshotAdapter catalogAgents;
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
      CatalogAgentSnapshotAdapter catalogAgents,
      SessionInitialSettings settings,
      HarnessCommandAcceptanceOrchestrator acceptance,
      ModelImageCountLimitResolver imageLimits,
      PlatformTransactionManager transactions,
      TurnPreparation turnPreparation,
      TurnStartProbe startProbe) {
    this.runtime = runtime;
    this.authorization = authorization;
    this.catalogAgents = catalogAgents;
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
    var history = runtime.getThreadHistory(threadId);
    UUID selectionHead = history.thread().headEntryId();
    var localSnapshot =
        LocalCompactionTarget.find(history.path(), threadId)
            .map(identity -> identity.agent())
            .orElse(null);
    UUID agentId =
        localSnapshot == null
            ? runtime
                .getManualCompactionAgentId(threadId)
                .orElseThrow(
                    () ->
                        DomainException.conflict(
                            "MANUAL_COMPACTION_UNAVAILABLE",
                            "no prior executable Agent is available"))
            : localSnapshot.agentId();
    var selected =
        Objects.requireNonNull(
            writes.execute(
                status ->
                    selectCompaction(
                        actorId, threadId, expectedHead, agentId, localSnapshot, selectionHead)));
    var prepared = turnPreparation.prepare(selected);
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var current =
                  selectCompaction(
                      actorId, threadId, expectedHead, agentId, localSnapshot, selectionHead);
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
      UUID actorId,
      UUID threadId,
      UUID expectedHead,
      UUID agentId,
      @Nullable AgentSnapshot frozenLocalSnapshot,
      UUID selectionHead) {
    QualifiedAgent qualified =
        frozenLocalSnapshot == null
            ? qualifyCompaction(actorId, threadId, agentId)
            : qualifyFrozenLocal(actorId, threadId, agentId, frozenLocalSnapshot);
    runtime.checkManualCompactionStart(threadId, expectedHead, qualified.snapshot());
    // The history path is immutable and bound to its head. Do not open a repeatable-read
    // history snapshot inside this read-committed admission transaction.
    if (frozenLocalSnapshot != null && !selectionHead.equals(expectedHead)) {
      throw DomainException.conflict("TURN_HEAD_CHANGED", "Compaction history head changed");
    }
    return select(TurnPreparation.Purpose.COMPACTION, actorId, threadId, qualified);
  }

  private QualifiedAgent qualifyCompaction(UUID actorId, UUID threadId, UUID agentId) {
    Grant grant = authorization.lockStart(actorId, threadId, agentId);
    var current = catalogAgents.readOwnerRevisionDriver(agentId, grant.agentOwnerId());
    if ("local".equals(current.driver())) {
      throw DomainException.conflict(
          "MANUAL_COMPACTION_UNAVAILABLE", "prior Local execution snapshot is unavailable");
    }
    return new QualifiedAgent(grant, settings.resolve(agentId, grant.agentOwnerId(), null));
  }

  private QualifiedAgent qualifyFrozenLocal(
      UUID actorId, UUID threadId, UUID agentId, AgentSnapshot snapshot) {
    Grant grant = authorization.lockStart(actorId, threadId, agentId);
    var current = catalogAgents.readOwnerRevisionDriver(agentId, grant.agentOwnerId());
    if (!agentId.equals(snapshot.agentId())
        || !grant.agentOwnerId().equals(snapshot.ownerId())
        || !Long.toString(current.revision()).equals(snapshot.version())
        || !"local".equals(current.driver())
        || !current.driver().equals(snapshot.driverId())) {
      throw DomainException.conflict(
          "MANUAL_COMPACTION_UNAVAILABLE", "current Local Agent no longer matches the prior turn");
    }
    return new QualifiedAgent(grant, snapshot);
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
