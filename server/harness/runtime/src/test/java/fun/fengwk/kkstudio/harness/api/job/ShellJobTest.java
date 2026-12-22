package fun.fengwk.kkstudio.harness.api.job;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.time.Instant;
import java.util.UUID;

class ShellJobTest {
  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  private ShellJob ready() {
    return new ShellJob(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        new EnvironmentId(UUID.randomUUID()),
        "call",
        "Build",
        "{}",
        ShellJobStatus.READY,
        null,
        null,
        null,
        NOW,
        NOW,
        null,
        null,
        NOW.plusSeconds(1800));
  }

  @Test
  void freezesStartDeadlineAndTerminalResult() {
    ShellJob ready = ready();
    ShellJob running = ready.start(NOW);
    running.validateUpdateFrom(ready);
    assertEquals(JobStatus.RUNNING, running.toJobView().status());
    ShellJob success = running.exited(0, false, "{}", NOW.plusSeconds(1));
    success.validateUpdateFrom(running);
    assertEquals(ShellJobStatus.SUCCEEDED, success.status());
    assertEquals(JobStatus.COMPLETED, success.toJobView().status());
    assertFalse(success.toJobView().stoppable());
    assertThrows(
        IllegalStateException.class, () -> success.finish(ShellJobStatus.FAILED, "{}", NOW));
    assertThrows(IllegalArgumentException.class, () -> running.validateUpdateFrom(success));
  }

  @Test
  void expiresReadyWithoutStartingAndFreezesRegistrationDeadline() {
    ShellJob ready = ready();
    ShellJob expired = ready.finish(ShellJobStatus.TIMED_OUT, "{}", ready.deadlineAt());
    expired.validateUpdateFrom(ready);
    assertNull(expired.startedAt());
    assertEquals(ShellJobStatus.TIMED_OUT, expired.status());
    ShellJob delayed = ready.start(NOW.plusSeconds(900));
    assertEquals(ready.deadlineAt(), delayed.deadlineAt());
    assertThrows(IllegalArgumentException.class, () -> ready.start(ready.deadlineAt()));
  }

  @Test
  void distinguishesNonzeroTimeoutAndUnknown() {
    ShellJob running = ready().start(NOW);
    assertEquals(ShellJobStatus.FAILED, running.exited(7, false, "{}", NOW).status());
    assertEquals(ShellJobStatus.TIMED_OUT, running.exited(7, true, "{}", NOW).status());
    assertEquals(
        JobStatus.UNKNOWN, running.finish(ShellJobStatus.UNKNOWN, null, NOW).toJobView().status());
  }

  @Test
  void cancellationIsFirstWriterAndProjectsStopping() {
    ShellJob ready = ready().requestCancellation(ShellJobCancelReason.USER, NOW);
    assertSame(ready, ready.requestCancellation(ShellJobCancelReason.MODEL, NOW));
    assertThrows(IllegalStateException.class, () -> ready.start(NOW));
    assertEquals(
        ShellJobStatus.CANCELLED, ready.finish(ShellJobStatus.CANCELLED, null, NOW).status());
    ShellJob running = ready().start(NOW).requestCancellation(ShellJobCancelReason.MODEL, NOW);
    assertEquals(JobStatus.STOPPING, running.toJobView().status());
    assertFalse(running.toJobView().stoppable());
    assertEquals(running.deadlineAt(), running.toJobView().deadlineAt());
    assertNull(running.toJobView().activity());
    assertEquals(ShellJobStatus.CANCELLED, running.exited(0, false, "{}", NOW).status());
    ShellJob completed = ready().start(NOW).exited(0, false, "{}", NOW);
    assertSame(completed, completed.requestCancellation(ShellJobCancelReason.USER, NOW));
  }

  @Test
  void definitelyUnsentResetPreservesDeadlineAndCancellation() {
    ShellJob running = ready().start(NOW).requestCancellation(ShellJobCancelReason.USER, NOW);
    ShellJob retry = running.notSent(NOW.plusSeconds(1));
    retry.validateUpdateFrom(running);
    assertEquals(ShellJobStatus.READY, retry.status());
    assertNull(retry.startedAt());
    assertEquals(running.deadlineAt(), retry.deadlineAt());
    assertEquals(ShellJobCancelReason.USER, retry.cancelReason());
    assertThrows(IllegalStateException.class, () -> retry.notSent(NOW));
    assertEquals(
        ShellJobStatus.UNKNOWN, running.finish(ShellJobStatus.UNKNOWN, null, NOW).status());
  }

  @Test
  void rejectsInvalidTransitionsAndUnfrozenIdentity() {
    ShellJob ready = ready();
    assertThrows(
        IllegalStateException.class, () -> ready.finish(ShellJobStatus.SUCCEEDED, "{}", NOW));
    assertThrows(IllegalArgumentException.class, () -> ready.start(NOW.plusSeconds(1800)));
    assertThrows(IllegalArgumentException.class, () -> ready.validateUpdateFrom(ready()));
    assertEquals(16, ShellJobLimits.PER_THREAD);
    assertEquals(32, ShellJobLimits.PER_ENVIRONMENT);
    assertEquals(NOW, ready.toJobView().startedAt());
  }
}
