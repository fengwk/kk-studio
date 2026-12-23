package fun.fengwk.kkstudio.harness.builtin.processor;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryPolicy;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelAttemptFailure;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupCooldowns;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupMemberExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupProgress;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.runtime.DriverWorkCommits;
import fun.fengwk.kkstudio.harness.runtime.retry.InvocationRetryDecision;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorExceptions;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 模型组失败的推进事务：目录守卫先于 Thread、私有 invocation 与 Work 锁，冷却与失败审计一起提交。 */
@Slf4j
final class ModelGroupFailureCommitter {
  private final DriverWorkCommits commits;
  private final ModelProcessorConfig config;
  private final ClaimedWork claim;
  private final UUID threadId;
  private final UUID invocationId;
  private final int attempt;
  private final String providerName;
  private final boolean groupInvocation;
  private final ModelStreamPublisher stream;

  ModelGroupFailureCommitter(
      DriverWorkCommits commits,
      ModelProcessorConfig config,
      ClaimedWork claim,
      UUID threadId,
      UUID invocationId,
      int attempt,
      String providerName,
      boolean groupInvocation,
      ModelStreamPublisher stream) {
    this.commits = Objects.requireNonNull(commits);
    this.config = Objects.requireNonNull(config);
    this.claim = Objects.requireNonNull(claim);
    this.threadId = Objects.requireNonNull(threadId);
    this.invocationId = Objects.requireNonNull(invocationId);
    this.attempt = attempt;
    this.providerName = Objects.requireNonNull(providerName);
    this.groupInvocation = groupInvocation;
    this.stream = Objects.requireNonNull(stream);
  }

  /** 非组调用或专用终止交给通用终态路径；围栏或持久化失败返回 LOST。 */
  ModelTerminalCommitter.Applied commit(ModelInvocationError error) {
    if (!groupInvocation) {
      return null;
    }
    try {
      return commits.transaction(claim, tx -> commitFailure(tx, error));
    } catch (ClaimLostSignal ignored) {
      return ModelTerminalCommitter.Applied.LOST;
    } catch (RuntimeException failure) {
      log.warn(
          "cannot persist model group failure for {}: {}",
          invocationId,
          ProcessorExceptions.describe(failure));
      return ModelTerminalCommitter.Applied.LOST;
    }
  }

  private ModelTerminalCommitter.Applied commitFailure(
      DriverWorkCommits.Commit tx, ModelInvocationError error) {
    BuiltinStore models = tx.privateStorage(BuiltinStore.class);
    // Unlocked discovery only; the current attempt and coordinates are fenced under Harness locks.
    ModelInvocation peek = models.findModelInvocation(invocationId).orElse(null);
    if (peek == null || !isCurrentRunningAttempt(peek)) {
      return ModelTerminalCommitter.Applied.LOST;
    }
    ModelGroupExecution group = peek.requestSpec().groupExecution();
    if (group == null) {
      return null;
    }
    ModelGroupProgress progress = requireValidProgress(peek, group);
    ModelGroupCooldowns.Guard cooldown = lockCooldown(tx, group, progress, error);
    if (tx.lockThread(threadId).isEmpty()) {
      return ModelTerminalCommitter.Applied.LOST;
    }
    ModelInvocation model = models.lockModelInvocation(invocationId).orElse(null);
    if (model == null
        || !isCurrentRunningAttempt(model)
        || !group.equals(model.requestSpec().groupExecution())
        || !progress.equals(model.groupProgress())) {
      return ModelTerminalCommitter.Applied.LOST;
    }
    Instant now = tx.now();
    boolean retryable = ModelFailureRetry.isRetryable(error, config, providerName);
    InvocationRetryPolicy policy = config.retryPolicyProvider().get();
    InvocationRetryDecision decision =
        InvocationRetryDecision.decide(
            policy, retryable, Math.addExact(progress.memberAttempts(), 1));
    return switch (ModelGroupFailureDecider.decide(error, group, retryable, decision.retry())) {
      case DEDICATED_TERMINAL -> null;
      case RETRY_CURRENT -> retryCurrent(
          tx,
          models,
          model,
          progress,
          ModelFailureRetry.delay(error, decision.delay(), policy.maxDelay()),
          error,
          now);
      case ADVANCE -> advance(tx, models, model, group, progress, error, now, cooldown);
    };
  }

  private boolean isCurrentRunningAttempt(ModelInvocation model) {
    return threadId.equals(model.threadId())
        && model.status() == ModelInvocationStatus.RUNNING
        && model.attempt() == attempt;
  }

  private static ModelGroupProgress requireValidProgress(
      ModelInvocation model, ModelGroupExecution group) {
    ModelGroupProgress progress = model.groupProgress();
    if (progress == null
        || progress.memberIndex() >= group.members().size()
        || progress.groupVersion() != group.groupVersion()) {
      throw new IllegalStateException("invalid durable group progress");
    }
    return progress;
  }

  private static ModelGroupCooldowns.Guard lockCooldown(
      DriverWorkCommits.Commit tx,
      ModelGroupExecution group,
      ModelGroupProgress progress,
      ModelInvocationError error) {
    if (group.cooldownSeconds() <= 0
        || error.kind() == ProviderErrorKind.CANCELLED
        || error.kind() == ProviderErrorKind.CONTEXT_LIMIT) {
      return null;
    }
    ModelGroupMemberExecution member = group.members().get(progress.memberIndex());
    return tx.privateStorage(ModelGroupCooldowns.class)
        .lock(
            group.groupName(),
            group.groupVersion(),
            member.model().modelName(),
            member.variant().id())
        .orElse(null);
  }

  private ModelTerminalCommitter.Applied retryCurrent(
      DriverWorkCommits.Commit tx,
      BuiltinStore models,
      ModelInvocation model,
      ModelGroupProgress progress,
      Duration delay,
      ModelInvocationError error,
      Instant now) {
    if (!tx.lockClaim()) {
      return ModelTerminalCommitter.Applied.LOST;
    }
    ModelAttemptFailure failure =
        ModelAttemptFailures.fromStream(
            attempt, stream.snapshot(), model, error, now, now.plus(delay));
    models.updateModelInvocation(
        model.retryReady(failure, now).withGroupProgress(progress.retryCurrent(), now));
    tx.touchThread();
    tx.reschedule(delay);
    return ModelTerminalCommitter.Applied.RETRY;
  }

  private ModelTerminalCommitter.Applied advance(
      DriverWorkCommits.Commit tx,
      BuiltinStore models,
      ModelInvocation model,
      ModelGroupExecution group,
      ModelGroupProgress progress,
      ModelInvocationError error,
      Instant now,
      ModelGroupCooldowns.Guard cooldown) {
    boolean exhausted = progress.memberIndex() + 1 >= group.members().size();
    tx.lockClaimForCompletion(exhausted);
    if (cooldown != null) {
      cooldown.freeze(now.plusSeconds(group.cooldownSeconds()));
    }
    ModelAttemptFailure failure =
        ModelAttemptFailures.fromStream(attempt, stream.snapshot(), model, error, now, now);
    if (exhausted) {
      models.updateModelInvocation(model.failAfterAttempt(error, failure, now));
      tx.touchThread();
      tx.complete();
      return ModelTerminalCommitter.Applied.TERMINAL;
    }
    models.updateModelInvocation(model.advanceGroupReady(failure, progress.nextMember(), now));
    tx.touchThread();
    tx.reschedule(Duration.ZERO);
    return ModelTerminalCommitter.Applied.RETRY;
  }
}
