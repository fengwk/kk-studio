package fun.fengwk.kkstudio.platform.interaction;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalInteractionService;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingInteractionQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessInteractionTargets;
import fun.fengwk.kkstudio.platform.harness.store.HarnessInteractionTargets.Source;
import fun.fengwk.kkstudio.platform.harness.store.HarnessInteractionTargets.Target;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** Executes the user's interaction choice on behalf of a different Agent, not as that Agent. */
@Service
public class ExecutionInteractionService {
  private final HarnessInteractionTargets targets;
  private final HarnessRuntime runtime;
  private final ExecutionLookup executions;
  private final SpaceAccess access;
  private final HarnessTurnAuthorization authorization;
  private final InteractionQueryService query;
  private final InteractionService builtin;
  private final LocalPendingInteractionQuery localTargets;
  private final LocalInteractionService local;
  private final TransactionTemplate snapshots;
  private final TransactionTemplate transactions;

  public ExecutionInteractionService(
      HarnessInteractionTargets targets,
      HarnessRuntime runtime,
      ExecutionLookup executions,
      SpaceAccess access,
      HarnessTurnAuthorization authorization,
      InteractionQueryService query,
      InteractionService builtin,
      LocalPendingInteractionQuery localTargets,
      LocalInteractionService local,
      PlatformTransactionManager transactionManager) {
    this.targets = targets;
    this.runtime = runtime;
    this.executions = executions;
    this.access = access;
    this.authorization = authorization;
    this.query = query;
    this.builtin = builtin;
    this.localTargets = localTargets;
    this.local = local;
    this.snapshots = new TransactionTemplate(transactionManager);
    this.snapshots.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    this.snapshots.setReadOnly(true);
    this.transactions = new TransactionTemplate(transactionManager);
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public InteractionPageDTO list(
      Execution execution, Long executionId, Long root, @Nullable String cursor) {
    if (execution.agent() == null
        || executions.find(executionId).filter(execution::equals).isEmpty()) {
      throw HarnessVisibility.notFound();
    }
    var eligible = new HashMap<Long, Optional<TurnIdentity>>();
    Function<Long, Optional<TurnIdentity>> turn =
        thread ->
            eligible.computeIfAbsent(
                thread,
                id ->
                    runtime
                        .findActiveThreadTurn(id)
                        .filter(
                            candidate ->
                                canHandle(execution, candidate) && !access.revoked(candidate)));
    return query.listForExecution(
        principal(execution),
        root,
        execution.space(),
        cursor,
        new InteractionQueryService.ExecutionFilter(
            (thread, interaction) ->
                turn.apply(thread)
                    .filter(
                        active -> {
                          var target = targets.invocation(root, interaction);
                          return target != null
                              && target.thread().equals(thread)
                              && target.turn().equals(active);
                        })
                    .isPresent(),
            (thread, control) ->
                turn.apply(thread)
                    .filter(active -> active.controlId().equals(control))
                    .isPresent()));
  }

  public record Receipt(
      String rootThreadId,
      String interactionId,
      UUID key,
      String status,
      @Nullable Instant acceptedAt,
      @Nullable String resultCode) {}

  public Receipt decide(
      Execution execution,
      Long executionId,
      Long root,
      Long interactionId,
      UUID key,
      ToolApprovalDecision decision) {
    Objects.requireNonNull(decision);
    return act(
        execution,
        executionId,
        root,
        interactionId,
        key,
        true,
        target -> {
          if (target.localRun() == null) {
            var invocation =
                builtin.decideAuthorizedApproval(
                    execution.actor(),
                    target.turn().controlId(),
                    new ToolApprovalCommand(target.thread(), interactionId, decision, key, null));
            return receipt(
                root, interactionId, key, decision.name(), invocation.approval().decidedAt(), null);
          }
          local.decideInteraction(
              target.thread(),
              target.localRun(),
              target.anchor(),
              target.turn(),
              interactionId,
              key,
              decision == ToolApprovalDecision.ALLOWED);
          return receipt(root, interactionId, key, decision.name(), null, null);
        });
  }

  /** Null answers mean explicit decline; an array is Builtin and an object is Local. */
  public Receipt answer(
      Execution execution,
      Long executionId,
      Long root,
      Long interactionId,
      UUID key,
      @Nullable JsonNode answers) {
    return act(
        execution,
        executionId,
        root,
        interactionId,
        key,
        false,
        target -> {
          if (target.localRun() == null) {
            var accepted =
                builtin.submitAuthorizedInput(
                    execution.actor(),
                    new TurnToolInputSubmissionCommand(
                        target.thread(),
                        execution.actor(),
                        target.turn().controlId(),
                        interactionId,
                        key,
                        answers == null,
                        builtinAnswers(answers)));
            return receipt(
                root, interactionId, key, "ACCEPTED", accepted.receipt().acceptedAt(), null);
          }
          var answer = JsonNodeFactory.instance.objectNode();
          if (answers == null) {
            answer.put("kind", "declined");
          } else {
            answer.put("kind", "answered").set("answers", answers);
          }
          var accepted =
              local.answerInteraction(
                  target.thread(),
                  target.localRun(),
                  target.anchor(),
                  target.turn(),
                  interactionId,
                  key,
                  answer);
          return receipt(
              root, interactionId, key, accepted.status().name(), null, accepted.resultCode());
        });
  }

  private Receipt act(
      Execution execution,
      Long executionId,
      Long root,
      Long interactionId,
      UUID key,
      boolean approval,
      Function<Target, Receipt> action) {
    Objects.requireNonNull(key);
    var probe =
        snapshots.execute(
            status -> {
              var source = targets.requireSource(execution, executionId);
              query.requireVisiblePublicRoot(principal(execution), root, execution.space());
              var target = findTarget(root, interactionId, key, approval);
              if (target == null || !canHandle(execution, target.turn())) {
                throw HarnessVisibility.notFound();
              }
              return new Probe(source, target);
            });
    return transactions.execute(
        status -> {
          var target = probe.target();
          var source = probe.source();
          authorization.lockInteraction(
              execution.actor(),
              execution.space(),
              execution.rootThread(),
              source.active().turn(),
              root,
              target.turn());
          targets.lock(execution, executionId, root, source, target);
          // Both services join this same physical transaction. They recheck the invocation/run and
          // accept only a still-current request or exact replay of existing durable evidence.
          return action.apply(target);
        });
  }

  private @Nullable Target findTarget(Long root, Long interaction, UUID key, boolean approval) {
    var invocation = targets.invocation(root, interaction);
    if (invocation != null) {
      return invocation;
    }
    var nativeTarget = localTargets.findTarget(root, interaction, key, approval).orElse(null);
    if (nativeTarget != null) {
      return targets.local(
          root, nativeTarget.threadId(), nativeTarget.launchEntryId(), nativeTarget.runId());
    }
    return approval ? null : targets.materializedAnswer(root, interaction);
  }

  private static boolean canHandle(Execution source, TurnIdentity target) {
    return source.actor().equals(target.actorId())
        && source.space().equals(target.spaceId())
        && source.agent() != null
        && !source.agent().equals(target.agent().agentId())
        && !source.controlId().equals(target.controlId());
  }

  private static StudioPrincipal principal(Execution execution) {
    // Only the actor's space membership matters, not any global Studio role.
    return new StudioPrincipal(execution.actor(), StudioRole.USER);
  }

  private static List<List<String>> builtinAnswers(@Nullable JsonNode answers) {
    if (answers == null) {
      return List.of();
    }
    if (!answers.isArray()) {
      throw DomainException.validation("answers", "Builtin answers must be an array of arrays");
    }
    var result = new ArrayList<List<String>>();
    for (var answer : answers) {
      if (!answer.isArray()) {
        throw DomainException.validation("answers", "Builtin answers must be an array of arrays");
      }
      var values = new ArrayList<String>();
      for (var value : answer) {
        if (!value.isString()) {
          throw DomainException.validation("answers", "Builtin answers must contain strings");
        }
        values.add(value.asString());
      }
      result.add(values);
    }
    return result;
  }

  private static Receipt receipt(
      Long root,
      Long interaction,
      UUID key,
      String status,
      @Nullable Instant acceptedAt,
      @Nullable String resultCode) {
    return new Receipt(
        root.toString(), interaction.toString(), key, status, acceptedAt, resultCode);
  }

  private record Probe(Source source, Target target) {}
}
