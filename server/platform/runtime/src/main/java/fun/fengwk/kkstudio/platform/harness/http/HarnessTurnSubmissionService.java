package fun.fengwk.kkstudio.platform.harness.http;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.local.LocalCompactionTarget;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Takes all product locks before the Harness admission and attachment transaction. */
@Service
public class HarnessTurnSubmissionService {
  private final HarnessRuntime runtime;
  private final HarnessTurnAuthorization authorization;
  private final AgentRuntimeReader agents;
  private final HarnessCommandAcceptanceOrchestrator acceptance;
  private final ModelImageCountLimitResolver imageLimits;
  private final TransactionTemplate writes;
  private final TurnPreparation turnPreparation;
  private final TurnStartProbe startProbe;
  private final ThreadOperationAdmission threadOperations;

  private record QualifiedAgent(Grant grant, AgentRuntime agent) {}

  private record Probe(TurnPreparation.Selection selection, @Nullable TurnReceipt replay) {}

  public HarnessTurnSubmissionService(
      HarnessRuntime runtime,
      HarnessTurnAuthorization authorization,
      AgentRuntimeReader agents,
      HarnessCommandAcceptanceOrchestrator acceptance,
      ModelImageCountLimitResolver imageLimits,
      PlatformTransactionManager transactions,
      TurnPreparation turnPreparation,
      TurnStartProbe startProbe,
      ThreadOperationAdmission threadOperations) {
    this.runtime = runtime;
    this.authorization = authorization;
    this.agents = agents;
    this.acceptance = acceptance;
    this.imageLimits = imageLimits;
    this.turnPreparation = turnPreparation;
    this.startProbe = startProbe;
    this.threadOperations = threadOperations;
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /**
   * Trusted acceptance boundary for a persisted workspace merge. The callback runs inside the
   * acceptance transaction and must lock/check the lease, merge row and occupancy, then invoke
   * {@code submission} (or skip it for an already-recorded receipt) before returning.
   */
  @FunctionalInterface
  public interface MergeAcceptance {
    void acceptInTransaction(Supplier<TurnReceipt> submission);
  }

  /**
   * Ordinary user submission path guarded by ThreadOperationAdmission; never accepts a
   * MergeAcceptance or merge operation identity.
   */
  public TurnReceipt submit(Long actorId, HarnessRuntimeRequestMapper.TurnSubmission input) {
    return submit(actorId, input, null, null);
  }

  public TurnReceipt submit(
      Long actorId,
      HarnessRuntimeRequestMapper.TurnSubmission input,
      @Nullable Runnable beforeAccept,
      @Nullable Runnable afterAccept) {
    if (input.controlId() != null) {
      var append =
          new TurnCommand.Append(
              input.threadId(), actorId, input.key(), input.controlId(), input.message());
      var replayTarget = runtime.findAcceptedAppendAuthorization(append);
      if (replayTarget.isPresent()) {
        return Objects.requireNonNull(
            writes.execute(
                status -> {
                  authorization.lockActive(actorId, input.threadId(), replayTarget.get());
                  return withHooks(
                      beforeAccept,
                      afterAccept,
                      () -> acceptance.submitTurn(append, null, replayTarget.get()));
                }));
      }
      runtime.rejectAppendKeyReuse(append);
      var target =
          runtime
              .findActiveTurn(input.threadId())
              .filter(turn -> turn.controlId().equals(input.controlId()))
              .orElseThrow(
                  () -> DomainException.conflict("TURN_TARGET_INACTIVE", "Turn is not active"));
      return Objects.requireNonNull(
          writes.execute(
              status -> {
                authorization.lockActive(actorId, input.threadId(), target);
                threadOperations.requireFree(input.threadId());
                BranchSettings settings =
                    runtime
                        .findCurrentSettings(input.threadId())
                        .orElseThrow(() -> DomainException.notFound("thread"));
                AgentRuntime agent =
                    "local".equals(target.agent().driverId())
                        ? agents.readCurrentAgent(
                            target.agent().agentId(), target.agent().ownerId())
                        : agents.readCurrent(
                            target.agent().agentId(),
                            target.agent().ownerId(),
                            settings.execution());
                return withHooks(
                    beforeAccept,
                    afterAccept,
                    () ->
                        acceptance.submitTurn(
                            append, imageLimits.resolve(agent.ownerId(), agent.model()), target));
              }));
    }
    return start(actorId, input, CommandKeyKind.EXTERNAL, beforeAccept, afterAccept);
  }

  /**
   * Dedicated merge-only start path, independent of ordinary {@code submit}. Its only admission is
   * wrapped by {@link MergeAcceptance} inside the acceptance transaction, which locks and verifies
   * the lease and merge operation before atomically recording the dispatch control reference.
   */
  public void submitWorkspaceMerge(
      Long actorId,
      Long threadId,
      UUID key,
      Long expectedHeadEntryId,
      Long agentId,
      @Nullable ExecutionSelection modelOverride,
      AgentMessage message,
      MergeAcceptance mergeAcceptance) {
    Objects.requireNonNull(mergeAcceptance, "mergeAcceptance");
    Objects.requireNonNull(message, "message");
    if (expectedHeadEntryId == null) {
      throw DomainException.validation("expectedHeadEntryId", "Merge start requires a head");
    }
    var input =
        new HarnessRuntimeRequestMapper.TurnSubmission(
            threadId, key, expectedHeadEntryId, agentId, modelOverride, null, message);
    MergeProbe probe =
        Objects.requireNonNull(
            writes.execute(
                status -> {
                  var selection = selectMessage(actorId, input);
                  boolean replay =
                      startProbe.replayOrCheckHead(
                          input.threadId(),
                          CommandKeyKind.MERGE,
                          input.key(),
                          input.expectedHeadEntryId());
                  return new MergeProbe(selection, replay);
                }));
    if (probe.replay()) {
      writes.executeWithoutResult(
          status -> {
            var current = selectMessage(actorId, input);
            mergeAcceptance.acceptInTransaction(
                () -> accept(actorId, input, current, null, CommandKeyKind.MERGE));
          });
      return;
    }
    var prepared = turnPreparation.prepare(probe.selection());
    writes.executeWithoutResult(
        status -> {
          var current = selectMessage(actorId, input);
          String preparation = turnPreparation.freeze(prepared, current);
          mergeAcceptance.acceptInTransaction(
              () -> accept(actorId, input, current, preparation, CommandKeyKind.MERGE));
        });
  }

  private record MergeProbe(TurnPreparation.Selection selection, boolean replay) {}

  private TurnReceipt start(
      Long actorId,
      HarnessRuntimeRequestMapper.TurnSubmission input,
      CommandKeyKind keyKind,
      @Nullable Runnable beforeAccept,
      @Nullable Runnable afterAccept) {
    Probe probe =
        Objects.requireNonNull(
            writes.execute(
                status -> {
                  var selection = selectMessage(actorId, input);
                  boolean replay =
                      startProbe.replayOrCheckHead(
                          input.threadId(), keyKind, input.key(), input.expectedHeadEntryId());
                  return new Probe(
                      selection,
                      replay
                          ? withHooks(
                              beforeAccept,
                              afterAccept,
                              () -> accept(actorId, input, selection, null, keyKind))
                          : null);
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
              threadOperations.requireFree(input.threadId());
              String preparation = turnPreparation.freeze(prepared, current);
              return withHooks(
                  beforeAccept,
                  afterAccept,
                  () -> accept(actorId, input, current, preparation, keyKind));
            }));
  }

  /** Idle compaction qualifies as a new execution, independently of the history's Actor. */
  CompactThreadResult compactIdle(Long actorId, Long threadId, Long expectedHead) {
    return compactIdle(actorId, threadId, expectedHead, null);
  }

  public CompactThreadResult compactIdleForExecution(Target target, Long expectedHead) {
    return compactIdle(target.actor(), target.threadId(), expectedHead, target);
  }

  private CompactThreadResult compactIdle(
      Long actorId, Long threadId, Long expectedHead, @Nullable Target target) {
    var history = runtime.getThreadHistory(threadId);
    Long selectionHead = history.thread().headEntryId();
    var localTarget = LocalCompactionTarget.find(history.path(), threadId).orElse(null);
    // The history path is immutable and bound to its head. Resolve the Agent outside the
    // read-committed admission transaction so no repeatable-read snapshot is opened inside it.
    Long priorAgentId =
        localTarget == null
            ? runtime.getManualCompactionAgentId(threadId).orElse(null)
            : localTarget.agent().agentId();
    var selected =
        Objects.requireNonNull(
            writes.execute(
                status ->
                    selectCompaction(
                        actorId,
                        threadId,
                        expectedHead,
                        localTarget,
                        priorAgentId,
                        selectionHead,
                        target)));
    var prepared = turnPreparation.prepare(selected);
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var current =
                  selectCompaction(
                      actorId,
                      threadId,
                      expectedHead,
                      localTarget,
                      priorAgentId,
                      selectionHead,
                      target);
              threadOperations.requireFree(threadId);
              String preparation = turnPreparation.freeze(prepared, current);
              return runtime.compactThread(
                  new CompactThreadCommand.Idle(
                      threadId,
                      actorId,
                      expectedHead,
                      AgentRuntimeAdapter.ref(current.agent()),
                      current.placement(),
                      current.spaceId(),
                      preparation));
            }));
  }

  private TurnPreparation.Selection selectCompaction(
      Long actorId,
      Long threadId,
      Long expectedHead,
      @Nullable TurnIdentity localTarget,
      @Nullable Long priorAgentId,
      Long selectionHead,
      @Nullable Target target) {
    Long agentId;
    if (localTarget != null) {
      agentId = localTarget.agent().agentId();
    } else if (priorAgentId != null) {
      agentId = priorAgentId;
    } else {
      throw DomainException.conflict(
          "MANUAL_COMPACTION_UNAVAILABLE", "no prior executable Agent is available");
    }
    Grant grant =
        target == null
            ? authorization.lockStart(actorId, threadId, agentId)
            : authorization.lockStart(actorId, threadId, agentId, target.space());
    if (target != null) {
      target.lockAndRecheck();
    }
    QualifiedAgent qualified =
        localTarget == null
            ? qualifyCompaction(agentId, grant)
            : qualifyFrozenLocal(localTarget, grant);
    runtime.checkManualCompactionStart(
        threadId, expectedHead, AgentRuntimeAdapter.ref(qualified.agent()));
    if (localTarget != null && !selectionHead.equals(expectedHead)) {
      throw DomainException.conflict("TURN_HEAD_CHANGED", "Compaction history head changed");
    }
    return select(TurnPreparation.Purpose.COMPACTION, actorId, threadId, qualified);
  }

  private QualifiedAgent qualifyCompaction(Long agentId, Grant grant) {
    AgentRuntime agent = agents.readCurrentAgent(agentId, grant.agentOwnerId());
    if (!agent.ownerId().equals(grant.agentOwnerId()) || "local".equals(agent.driverId())) {
      throw DomainException.conflict(
          "MANUAL_COMPACTION_UNAVAILABLE", "prior Local execution snapshot is unavailable");
    }
    return new QualifiedAgent(grant, agent);
  }

  private QualifiedAgent qualifyFrozenLocal(TurnIdentity localTarget, Grant grant) {
    var agentRef = localTarget.agent();
    AgentRuntime agent = agents.readCurrentAgent(agentRef.agentId(), grant.agentOwnerId());
    if (!agentRef.agentId().equals(agent.agentId())
        || !grant.agentOwnerId().equals(agent.ownerId())
        || !"local".equals(agent.driverId())
        || !agent.driverId().equals(agentRef.driverId())) {
      throw DomainException.conflict(
          "MANUAL_COMPACTION_UNAVAILABLE", "current Local Agent no longer matches the prior turn");
    }
    return new QualifiedAgent(grant, agent);
  }

  private TurnPreparation.Selection selectMessage(
      Long actorId, HarnessRuntimeRequestMapper.TurnSubmission input) {
    return select(
        TurnPreparation.Purpose.MESSAGE,
        actorId,
        input.threadId(),
        qualify(actorId, input.threadId(), input.agentId(), input.modelOverride()));
  }

  private QualifiedAgent qualify(
      Long actorId, Long threadId, Long agentId, @Nullable ExecutionSelection modelOverride) {
    Grant grant = authorization.lockStart(actorId, threadId, agentId);
    if (modelOverride != null && !grant.agentOwnerId().equals(actorId)) {
      throw DomainException.validation("modelOverride", "A shared Agent cannot be overridden");
    }
    AgentRuntime agent = agents.resolve(agentId, modelOverride);
    if (!agent.ownerId().equals(grant.agentOwnerId())) {
      throw DomainException.conflict("ASSET_OWNER_CHANGED", "Agent authorization changed");
    }
    return new QualifiedAgent(grant, agent);
  }

  private TurnPreparation.Selection select(
      TurnPreparation.Purpose purpose, Long actorId, Long threadId, QualifiedAgent qualified) {
    Long sessionId =
        runtime.findThreadSessionId(threadId).orElseThrow(() -> DomainException.notFound("thread"));
    return turnPreparation.select(
        purpose,
        actorId,
        new TurnPreparation.Target(sessionId, threadId),
        qualified.grant().spaceId(),
        qualified.grant().placement(),
        qualified.agent());
  }

  private TurnReceipt accept(
      Long actorId,
      HarnessRuntimeRequestMapper.TurnSubmission input,
      TurnPreparation.Selection selection,
      @Nullable String preparationJson,
      CommandKeyKind keyKind) {
    AgentRuntime agent = selection.agent();
    return acceptance.submitTurn(
        new TurnCommand.Start(
            input.threadId(),
            actorId,
            input.key(),
            input.expectedHeadEntryId(),
            agent.executionOverride(),
            input.message(),
            AgentRuntimeAdapter.ref(agent),
            selection.placement(),
            selection.spaceId(),
            preparationJson,
            keyKind),
        imageLimits.resolve(agent.ownerId(), agent.model()),
        null);
  }

  private static <T> T withHooks(
      @Nullable Runnable before, @Nullable Runnable after, Supplier<T> body) {
    if (before != null) {
      before.run();
    }
    T result = body.get();
    if (after != null) {
      after.run();
    }
    return result;
  }
}
