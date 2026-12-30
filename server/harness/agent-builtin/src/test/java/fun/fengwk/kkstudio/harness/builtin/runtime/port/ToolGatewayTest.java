package fun.fengwk.kkstudio.harness.builtin.runtime.port;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolEditReview;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.builtin.port.PortTestData;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.ExpectedFile;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

/** ToolGateway public contract：preflight outcomes、admission certainty 与 value validation。 */
class ToolGatewayTest {

  @Test
  void executionFreezesTheKeyAndTheRequest() {
    ToolGateway.RemoteExecutionObserver observer = recordingObserver();
    Long threadId = id(7);
    ToolGateway.Execution execution =
        new ToolGateway.Execution(
            id(9),
            scope(threadId),
            PortTestData.toolRequest(),
            ToolApproval.notRequired(),
            observer,
            null);
    assertEquals(id(9), execution.invocationId());
    assertEquals(threadId, execution.scope().threadId());
    assertEquals(id(195), execution.scope().rootSessionId());
    assertEquals(TurnMediaCapabilities.NONE, execution.scope().mediaCapabilities());

    assertEquals(PortTestData.toolRequest(), execution.request());
    assertEquals(ToolApproval.notRequired(), execution.approval());
    assertSame(observer, execution.remoteExecutions());
    assertNull(execution.expectedFile());
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolGateway.Execution(
                id(1), scope(id(1)), null, ToolApproval.notRequired(), observer, null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolGateway.Execution(
                id(1), scope(id(1)), PortTestData.toolRequest(), null, observer, null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolGateway.Execution(
                id(1),
                scope(id(1)),
                PortTestData.toolRequest(),
                ToolApproval.notRequired(),
                null,
                null));

    ExpectedFile expectedFile =
        new ExpectedFile(
            "/tmp/file.txt", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
    ToolEditReview review = new ToolEditReview(expectedFile, "diff", null);
    ToolApproval reviewedApproval =
        new ToolApproval(
            true,
            ToolApprovalDecision.ALLOWED,
            key(2),
            id(170),
            "approved",
            Instant.parse("2026-07-01T00:00:00Z"),
            Instant.parse("2026-07-01T00:00:01Z"),
            review);
    ToolGateway.Execution reviewedExecution =
        new ToolGateway.Execution(
            id(9), scope(id(7)), PortTestData.toolRequest(), reviewedApproval, observer, null);
    assertSame(reviewedApproval, reviewedExecution.approval());
    assertEquals(expectedFile, reviewedExecution.expectedFile());
  }

  @Test
  void askValidatesTheCanonicalReason() {
    assertEquals("needs confirmation", new ToolGateway.Ask("needs confirmation").reason());
    assertThrows(NullPointerException.class, () -> new ToolGateway.Ask(null));
    assertThrows(IllegalArgumentException.class, () -> new ToolGateway.Ask(" "));
    assertThrows(IllegalArgumentException.class, () -> new ToolGateway.Ask(" padded "));
    assertThrows(IllegalArgumentException.class, () -> new ToolGateway.Ask("r".repeat(1025)));
  }

  @Test
  void allowAndDenyValidateTheirFacts() {
    ToolInvocationError error = new ToolInvocationError("DENIED", "no");
    assertEquals(new ToolGateway.Allow(), new ToolGateway.Allow());
    assertThrows(NullPointerException.class, () -> new ToolGateway.Deny(null));
    assertEquals(error, new ToolGateway.Deny(error).error());
  }

  @Test
  void admissionOutcomesValidateTheirFacts() {
    ToolGateway.Run run = noopRun();
    assertSame(run, new ToolGateway.Admitted(run).run());
    assertThrows(NullPointerException.class, () -> new ToolGateway.Admitted(null));
    ToolInvocationError error = new ToolInvocationError("BUSY", "busy");
    assertThrows(NullPointerException.class, () -> new ToolGateway.Busy(null));
    assertThrows(IllegalArgumentException.class, () -> new ToolGateway.Busy(Duration.ZERO));
    assertThrows(
        IllegalArgumentException.class, () -> new ToolGateway.Busy(Duration.ofSeconds(-1)));
    assertThrows(
        IllegalArgumentException.class, () -> new ToolGateway.Busy(Duration.ofNanos(1_500_000)));
    assertEquals(Duration.ofSeconds(3), new ToolGateway.Busy(Duration.ofSeconds(3)).retryAfter());
    assertThrows(NullPointerException.class, () -> new ToolGateway.Rejected(null));
    assertEquals(error, new ToolGateway.Rejected(error).error());
  }

  @Test
  void completionsValidateTheirFacts() {
    ToolInvocationError error = new ToolInvocationError("RATE_LIMITED", "slow down");
    assertThrows(NullPointerException.class, () -> new ToolGateway.Succeeded(null));
    assertThrows(NullPointerException.class, () -> new ToolGateway.Cancelled(null));
    assertThrows(NullPointerException.class, () -> new ToolGateway.Unknown(null));
    assertEquals(error, new ToolGateway.Cancelled(error).error());
    assertEquals(error, new ToolGateway.Unknown(error).error());
    ToolGateway.Failed retryable = new ToolGateway.Failed(error, true);
    assertEquals(error, retryable.error());
    assertTrue(retryable.retryable());
    assertFalse(new ToolGateway.Failed(error, false).retryable());
    assertThrows(NullPointerException.class, () -> new ToolGateway.Failed(null, true));
  }

  @Test
  void preflightAndAdmitAcceptValidInputs() {
    ToolGateway gateway =
        new ToolGateway() {
          @Override
          public PreflightResult preflight(ToolInvocationRequest request, ExecutionScope scope) {
            return new ToolGateway.Allow();
          }

          @Override
          public Admission admit(Execution execution) {
            return new ToolGateway.Admitted(noopRun());
          }

          @Override
          public Run reattach(ReattachExecution execution) {
            return noopRun();
          }
        };
    assertEquals(
        new ToolGateway.Allow(), gateway.preflight(PortTestData.toolRequest(), scope(id(5))));
    ToolGateway.Admission result =
        gateway.admit(
            new ToolGateway.Execution(
                id(5),
                scope(id(3)),
                PortTestData.toolRequest(),
                ToolApproval.notRequired(),
                recordingObserver(),
                null));
    assertTrue(result instanceof ToolGateway.Admitted);
    ToolGateway.Run run = ((ToolGateway.Admitted) result).run();
    assertNotNull(run.execute(partial -> {}));
    run.close();

    EnvironmentId envId = new EnvironmentId(id(1001));
    ToolGateway.ReattachExecution reattachExecution =
        new ToolGateway.ReattachExecution(
            PortTestData.toolRequest(),
            envId,
            id(8),
            "fs.read",
            Duration.ofSeconds(30),
            recordingObserver());
    ToolGateway.Run reattachRun = gateway.reattach(reattachExecution);
    assertNotNull(reattachRun.execute(partial -> {}));
    reattachRun.close();
  }

  @Test
  void reattachExecutionValidation() {
    ToolInvocationRequest request = PortTestData.toolRequest();
    EnvironmentId envId = new EnvironmentId(id(1002));
    Long remoteExecutionId = id(1003);
    Duration timeout = Duration.ofSeconds(10);
    ToolGateway.RemoteExecutionObserver observer = recordingObserver();

    ToolGateway.ReattachExecution valid =
        new ToolGateway.ReattachExecution(
            request, envId, remoteExecutionId, "fs.read", timeout, observer);
    assertSame(request, valid.request());
    assertSame(envId, valid.environmentId());
    assertSame(remoteExecutionId, valid.remoteExecutionId());
    assertEquals(timeout, valid.timeout());
    assertSame(observer, valid.remoteExecutions());

    assertThrows(
        NullPointerException.class,
        () ->
            new ToolGateway.ReattachExecution(
                null, envId, remoteExecutionId, "fs.read", timeout, observer));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolGateway.ReattachExecution(
                request, null, remoteExecutionId, "fs.read", timeout, observer));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolGateway.ReattachExecution(request, envId, null, "fs.read", timeout, observer));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolGateway.ReattachExecution(
                request, envId, remoteExecutionId, "fs.read", null, observer));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolGateway.ReattachExecution(
                request, envId, remoteExecutionId, "fs.read", timeout, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ToolGateway.ReattachExecution(
                request, envId, remoteExecutionId, "fs.read", Duration.ofNanos(500), observer));
  }

  /** 测试用的冻结上下文事实：Harness 在 admission 前随执行描述传入。 */
  private static ToolGateway.ExecutionScope scope(Long threadId) {
    return new ToolGateway.ExecutionScope(
        threadId,
        id(195),
        TurnMediaCapabilities.NONE,
        new TurnIdentity(
            id(196),
            id(201),
            id(202),
            new TurnIdentity.AgentRef(id(203), id(201), "builtin"),
            null,
            List.of(),
            0),
        id(197),
        ImageInputTier.P1080);
  }

  /** 测试显式提供的观察者，不代替生产登记实现。 */
  private static ToolGateway.RemoteExecutionObserver recordingObserver() {
    return new ToolGateway.RemoteExecutionObserver() {
      @Override
      public boolean tryStart(
          Long remoteExecutionId, EnvironmentId environmentId, String capability) {
        return true;
      }

      @Override
      public void confirmExit(Long remoteExecutionId) {}

      @Override
      public void confirmNotStarted(Long remoteExecutionId) {}
    };
  }

  private static ToolGateway.Run noopRun() {
    return new ToolGateway.Run() {
      @Override
      public ToolGateway.Completion execute(Consumer<ToolResult> progress) {
        return new ToolGateway.Unknown(new ToolInvocationError("NOOP", "noop"));
      }

      @Override
      public void close() {
        // 幂等释放
      }
    };
  }
}
