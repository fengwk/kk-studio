package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.harness.api.tool.ToolArgumentCanonicalizer;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCancelledException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest.Execution;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.environment.capability.ExpectedFile;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.tool.BoundEnvironment;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Platform 的 {@link BoundEnvironment} 适配实现：把异步 {@link EnvironmentCapabilityTransport} 收敛为阻塞调用。
 *
 * <p>每次执行生成独立 execution id，发送前经 {@link ToolGateway.RemoteExecutionObserver#tryStart} 持久登记；登记失败绝不发送。
 */
final class PlatformBoundEnvironment implements BoundEnvironment {

  private final EnvironmentId environmentId;
  private final EnvironmentCapabilityTransport capabilityTransport;
  private final String modelCallId;
  private final ExpectedFile expectedFile;
  private final ToolGateway.RemoteExecutionObserver remoteExecutions;
  private final Long controlId;
  private final String executionCwd;
  private final String imageInputTier;
  private final IdGenerator idGenerator;

  PlatformBoundEnvironment(
      EnvironmentId environmentId,
      EnvironmentCapabilityTransport capabilityTransport,
      String modelCallId,
      ExpectedFile expectedFile,
      ToolGateway.RemoteExecutionObserver remoteExecutions,
      Long controlId,
      String executionCwd,
      String imageInputTier,
      IdGenerator idGenerator) {
    this.environmentId = Objects.requireNonNull(environmentId, "environmentId");
    this.capabilityTransport = Objects.requireNonNull(capabilityTransport, "capabilityTransport");
    this.modelCallId = Objects.requireNonNull(modelCallId, "modelCallId");
    this.expectedFile = expectedFile;
    this.remoteExecutions = Objects.requireNonNull(remoteExecutions, "remoteExecutions");
    this.controlId = controlId;
    this.executionCwd = executionCwd;
    this.imageInputTier = imageInputTier;
    this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
  }

  /**
   * 发送并阻塞等待单一绝对 deadline。{@code request.timeout} 是远端执行预算，{@code terminalDeliveryGrace}
   * 是终态传输恢复窗；两者只合成一次从发送前起算的等待上界，partial 与重连都不延长它。{@code timeout} 为 0 表示显式无界，不会因恢复窗变成有界等待。
   *
   * <p>发送前异常（Busy / Unavailable / SendUncertain）原样向上抛出，由 Gateway 按类型分类。拿到句柄后，任何未能以真实 terminal
   * 收敛的异常退出都会先补一个异常终态并调用 {@code terminate(CANCELLED)}，把远端在途执行与 transfer 释放掉；清理自身的失败只作为 suppressed
   * 附加到原异常，绝不覆盖或吞掉原始失败。等待超时以 {@code TIMED_OUT} 收尾并抛出 {@link
   * EnvironmentCapabilitySendUncertainException}，调用线程中断则以 {@code CANCELLED} 收尾并原样抛出 {@link
   * InterruptedException}。
   */
  @Override
  public ToolResult execute(
      EnvironmentCapabilityDescriptor capability,
      ToolExecutionRequest request,
      Consumer<ToolResult> progress)
      throws InterruptedException {
    Objects.requireNonNull(capability, "capability");
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(progress, "progress");
    // 每次实际远端调用拥有独立身份；参数构造校验必须先于登记，登记成功才允许发送。
    String arguments = request.call().argumentsJson();
    if (EnvironmentCapabilityIds.PROCESS_EXEC.equals(capability.id())) {
      arguments = ToolArgumentCanonicalizer.processArguments(arguments);
    }
    Long remoteExecutionId = idGenerator.nextId();
    EnvironmentCapabilityExecutionRequest capabilityRequest =
        new EnvironmentCapabilityExecutionRequest(
            capability,
            new EnvironmentCapabilityCall(remoteExecutionId.toString(), arguments),
            request.timeout(),
            expectedFile,
            controlId != null && EnvironmentCapabilityIds.PROCESS_EXEC.equals(capability.id())
                ? new Execution(
                    remoteExecutionId,
                    controlId,
                    Objects.requireNonNull(executionCwd, "executionCwd"))
                : null,
            imageInputTier);
    CompletableFuture<EnvironmentCapabilityResult> terminal = new CompletableFuture<>();
    EnvironmentCapabilityExecutionListener listener =
        listener(terminal, progress, remoteExecutionId);
    if (!remoteExecutions.tryStart(remoteExecutionId, environmentId, capability.id().value())) {
      throw new EnvironmentCapabilityCancelledException(
          "remote execution was not started because the tool generation is stopped or no"
              + " longer owned");
    }
    long startNanos = System.nanoTime();
    EnvironmentCapabilityExecutionHandle transportHandle =
        invoke(capabilityRequest, listener, remoteExecutionId);
    // 句柄为 null 属于契约违反，不是已发送的在途执行，因此这里不进入下方的中止清理。
    if (transportHandle == null) {
      throw new IllegalStateException(
          "remote capability returned a null execution handle; outcome cannot be confirmed");
    }
    try {
      return awaitTerminal(
          terminal, transportHandle, request.timeout(), startNanos, remoteExecutionId);
    } catch (InterruptedException interrupted) {
      RemoteToolExecution.releaseInFlight(
          terminal, transportHandle, EnvironmentCapabilityTerminationCause.CANCELLED, interrupted);
      throw interrupted;
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new IllegalStateException(
          "remote capability failed with a non-runtime error; outcome cannot be confirmed",
          failed.getCause());
    } catch (RuntimeException | Error failure) {
      RemoteToolExecution.releaseInFlight(
          terminal, transportHandle, EnvironmentCapabilityTerminationCause.CANCELLED, failure);
      throw failure;
    }
  }

  /** partial 进度与终态收敛回调；退出 ACK 总是确认本次远端执行，即使结果已异常完成。 */
  private EnvironmentCapabilityExecutionListener listener(
      CompletableFuture<EnvironmentCapabilityResult> terminal,
      Consumer<ToolResult> progress,
      Long remoteExecutionId) {
    return new EnvironmentCapabilityExecutionListener() {
      @Override
      public void onPartial(EnvironmentCapabilityResult partial) {
        if (!terminal.isDone()) {
          progress.accept(
              RemoteToolExecution.toToolResult(partial, remoteExecutionId, modelCallId));
        }
      }

      @Override
      public void onComplete(EnvironmentCapabilityResult result) {
        terminal.complete(result);
      }

      @Override
      public void onError(Throwable error) {
        terminal.completeExceptionally(error);
      }

      @Override
      public void onExitConfirmed() {
        // 退出 ACK 独立于结果 future：即使结果已异常完成，迟到 ACK 仍必须确认本次远端执行。
        remoteExecutions.confirmExit(remoteExecutionId);
      }
    };
  }

  /** 发送请求；只有传输端口明确保证的发送前 Busy / Unavailable 才能确认未启动，其它异常不构成未发送证据。 */
  private EnvironmentCapabilityExecutionHandle invoke(
      EnvironmentCapabilityExecutionRequest capabilityRequest,
      EnvironmentCapabilityExecutionListener listener,
      Long remoteExecutionId) {
    try {
      return capabilityTransport.invoke(environmentId, capabilityRequest, listener);
    } catch (EnvironmentCapabilityBusyException
        | EnvironmentCapabilityUnavailableException notExecuted) {
      confirmNotStarted(remoteExecutionId, notExecuted);
      throw notExecuted;
    }
  }

  /** 记录“确定未发送”；持久化失败只作为 suppressed 附加到原始失败，并以安全诊断替换抛出。 */
  private void confirmNotStarted(Long remoteExecutionId, RuntimeException notExecuted) {
    try {
      remoteExecutions.confirmNotStarted(remoteExecutionId);
    } catch (RuntimeException | Error confirmationFailure) {
      confirmationFailure.addSuppressed(notExecuted);
      if (confirmationFailure instanceof RuntimeException) {
        // Unknown 分类会记录异常 message；只提供安全诊断，原始持久化失败仍作为 cause 保留。
        throw new IllegalStateException(
            "phase=REMOTE_NOT_STARTED_CONFIRM; exception="
                + confirmationFailure.getClass().getSimpleName(),
            confirmationFailure);
      }
      throw confirmationFailure;
    }
  }

  /**
   * 等待真实终态。超时以 {@code TIMED_OUT} 抢占后抛出；若终态已在竞态中完成，优先交付真实结果或真实失败。
   *
   * <p>恢复窗必须是已声明的非负 Duration：缺失或负值属于契约违反，交由调用方按中止路径清理。
   */
  private ToolResult awaitTerminal(
      CompletableFuture<EnvironmentCapabilityResult> terminal,
      EnvironmentCapabilityExecutionHandle transportHandle,
      Duration timeout,
      long startNanos,
      Long remoteExecutionId)
      throws InterruptedException, ExecutionException {
    Duration grace = requireTerminalDeliveryGrace(transportHandle);
    EnvironmentCapabilityResult result;
    if (timeout.isZero()) {
      // 0 是显式无界执行预算：grace 只描述恢复窗，不能把它缩短成有界等待。
      result = terminal.get();
    } else {
      // Adding delivery grace can exceed the timer range even when the execution budget fits.
      long waitNanos = TimeUnit.NANOSECONDS.convert(timeout.plus(grace));
      long remainingNanos = Math.max(0L, waitNanos - (System.nanoTime() - startNanos));
      try {
        result = terminal.get(remainingNanos, TimeUnit.NANOSECONDS);
      } catch (TimeoutException timedOut) {
        result =
            awaitAfterTimeout(terminal, transportHandle, Duration.ofNanos(waitNanos), timedOut);
      }
    }
    if (result == null) {
      throw new IllegalStateException(
          "remote capability completed without a result; outcome cannot be confirmed");
    }
    return RemoteToolExecution.toToolResult(result, remoteExecutionId, modelCallId);
  }

  private static Duration requireTerminalDeliveryGrace(
      EnvironmentCapabilityExecutionHandle transportHandle) {
    Duration grace = transportHandle.terminalDeliveryGrace();
    if (grace == null) {
      throw new IllegalStateException(
          "remote capability returned a null terminal delivery grace;"
              + " outcome cannot be confirmed");
    }
    if (grace.isNegative()) {
      throw new IllegalStateException(
          "remote capability returned a negative terminal delivery grace: "
              + grace
              + "; outcome cannot be confirmed");
    }
    return grace;
  }

  /** 超时后只有在仍无终态时才由 runtime 抢占；否则重新取已完成的真实终态。 */
  private static EnvironmentCapabilityResult awaitAfterTimeout(
      CompletableFuture<EnvironmentCapabilityResult> terminal,
      EnvironmentCapabilityExecutionHandle transportHandle,
      Duration waitBudget,
      TimeoutException timedOut)
      throws InterruptedException, ExecutionException {
    EnvironmentCapabilitySendUncertainException timeoutException =
        new EnvironmentCapabilitySendUncertainException(
            "remote capability timed out waiting for terminal outcome after " + waitBudget,
            timedOut);
    if (!terminal.completeExceptionally(timeoutException)) {
      return terminal.get();
    }
    RemoteToolExecution.terminate(
        transportHandle, EnvironmentCapabilityTerminationCause.TIMED_OUT, timeoutException);
    throw timeoutException;
  }
}
