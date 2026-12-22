package fun.fengwk.kkstudio.harness.runtime.execution;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 跨实例远端退出对账器。
 *
 * <p>当目标 Environment 达到 READY 状态时，异步读取该 Environment 下全部尚未确认的 REMOTE 退出事实。 对属于非 RUNNING 工具的事实（包括
 * Tool 行已删除）通过 {@link EnvironmentCapabilityTransport#attach} 挂接仅确认退出的监听器； 属于 RUNNING 工具的事实全部跳过，留给
 * ToolProcessor 挂接。
 */
@Slf4j
public final class RemoteExitReconciler {

  /** Platform-owned env operations are not capability invocations. */
  public interface EnvironmentOperations {
    boolean includes(UUID operationId);

    /** A null target scans only due operations on this node; READY wakes a single target. */
    void reconcile(EnvironmentId readyTarget);
  }

  private final EnvironmentOperations envOperations;
  private final AtomicBoolean sweeping = new AtomicBoolean();
  private final HarnessStore store;
  private final EnvironmentCapabilityTransport transport;
  private final ExecutionExitConfirmer exitConfirmer;
  private final Executor executor;

  public RemoteExitReconciler(
      HarnessStore store,
      EnvironmentCapabilityTransport transport,
      ExecutionExitConfirmer exitConfirmer,
      Executor executor) {
    this(store, transport, exitConfirmer, executor, null);
  }

  public RemoteExitReconciler(
      HarnessStore store,
      EnvironmentCapabilityTransport transport,
      ExecutionExitConfirmer exitConfirmer,
      Executor executor,
      EnvironmentOperations envOperations) {
    this.envOperations = envOperations;
    this.store = Objects.requireNonNull(store, "store");
    this.transport = Objects.requireNonNull(transport, "transport");
    this.exitConfirmer = Objects.requireNonNull(exitConfirmer, "exitConfirmer");
    this.executor = Objects.requireNonNull(executor, "executor");
  }

  /**
   * Environment READY 事件回调：异步排期远端退出事实对账。
   *
   * <p>立即返回，不在调用线程上访问数据库或传输。
   */
  public void onEnvironmentReady(EnvironmentId environmentId) {
    Objects.requireNonNull(environmentId, "environmentId");
    try {
      executor.execute(
          () -> {
            reconcileEnvironmentOperations(environmentId);
            reconcile(environmentId);
          });
    } catch (RejectedExecutionException error) {
      log.warn(
          "remote exit reconciliation rejected: environmentId={}, reason={}",
          environmentId,
          error.getMessage());
    }
  }

  public void sweepEnvironmentOperations() {
    if (!sweeping.compareAndSet(false, true)) {
      return;
    }
    try {
      executor.execute(
          () -> {
            try {
              reconcileEnvironmentOperations(null);
            } finally {
              sweeping.set(false);
            }
          });
    } catch (RejectedExecutionException error) {
      sweeping.set(false);
      log.warn("env operation exit sweep rejected");
    }
  }

  private void reconcileEnvironmentOperations(EnvironmentId ready) {
    if (envOperations != null) {
      try {
        envOperations.reconcile(ready);
      } catch (RuntimeException failure) {
        log.warn(
            "env operation exit reconciliation failed: {}", failure.getClass().getSimpleName());
      }
    }
  }

  private void reconcile(EnvironmentId environmentId) {
    List<ExecutionExitFact> candidates;
    try {
      candidates =
          store.transaction(
              tx -> {
                List<ExecutionExitFact> unconfirmed =
                    tx.exits().loadUnconfirmedRemote(environmentId);
                if (unconfirmed.isEmpty()) {
                  return List.of();
                }
                List<ExecutionExitFact> attachable = new ArrayList<>();
                Map<UUID, Boolean> runningByInvocationId = new HashMap<>();
                for (ExecutionExitFact fact : unconfirmed) {
                  if (fact.capability() == null
                      || (envOperations != null && envOperations.includes(fact.executionId()))) {
                    continue;
                  }
                  if (fact.kind() == ExecutionExitKind.JOB) {
                    boolean running =
                        tx.shellJobs()
                            .find(fact.executionId())
                            .map(job -> !job.status().terminal())
                            .orElse(false);
                    if (!running) {
                      attachable.add(fact);
                    }
                    continue;
                  }
                  // 父执行为 DRIVER 的远端事实留给对应 Driver 自己恢复，此处只处理父执行为 TOOL 的 REMOTE 事实。
                  boolean isToolParent =
                      tx.exits()
                          .find(fact.parentExecutionId())
                          .map(parent -> parent.kind() == ExecutionExitKind.TOOL)
                          .orElse(false);
                  if (!isToolParent) {
                    continue;
                  }
                  boolean isRunning =
                      runningByInvocationId.computeIfAbsent(
                          fact.invocationId(),
                          id ->
                              tx.tools()
                                  .find(id)
                                  .map(tool -> tool.status() == ToolInvocationStatus.RUNNING)
                                  .orElse(false));
                  if (isRunning) {
                    log.debug(
                        "skipping remote exit {} of invocation {}: the tool is still running",
                        fact.executionId(),
                        fact.invocationId());
                  } else {
                    attachable.add(fact);
                  }
                }
                return List.copyOf(attachable);
              });
    } catch (RuntimeException error) {
      log.warn(
          "failed to query unconfirmed remote exits: environmentId={}, reason={}",
          environmentId,
          error.getMessage());
      return;
    }

    for (ExecutionExitFact fact : candidates) {
      try {
        transport.attach(
            environmentId, fact.executionId(), fact.capability(), createExitOnlyListener(fact));
      } catch (IllegalArgumentException error) {
        log.debug(
            "skipping unconfirmed fact because execution is already registered: executionId={}, reason={}",
            fact.executionId(),
            error.getMessage());
      } catch (EnvironmentCapabilityUnavailableException error) {
        log.warn(
            "deferring remote exit because capability is unavailable: executionId={}, reason={}",
            fact.executionId(),
            error.getMessage());
      }
    }
  }

  private EnvironmentCapabilityExecutionListener createExitOnlyListener(ExecutionExitFact fact) {
    return new EnvironmentCapabilityExecutionListener() {
      @Override
      public void onComplete(EnvironmentCapabilityResult result) {
        // 忽略终态结果
      }

      @Override
      public void onError(Throwable error) {
        // 忽略异常（包括 NOT_FOUND），事实保持 UNCONFIRMED
      }

      @Override
      public void onExitConfirmed() {
        exitConfirmer.confirm(fact, ExecutionExitState.REMOTE_ACKNOWLEDGED);
      }
    };
  }
}
