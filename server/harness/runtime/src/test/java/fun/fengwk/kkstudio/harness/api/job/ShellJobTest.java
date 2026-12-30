package fun.fengwk.kkstudio.harness.api.job;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.time.Instant;

class ShellJobTest {
  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  private ShellJob ready() {
    return ready("Build");
  }

  private ShellJob ready(String title) {
    return ready(TestIds.id(25001L), title);
  }

  private ShellJob ready(Long jobId, String title) {
    return new ShellJob(
        jobId,
        TestIds.id(25002L),
        TestIds.id(25003L),
        new EnvironmentId(TestIds.id(25004L)),
        "call",
        title,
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
    ShellJob success = running.finish(ShellJobStatus.SUCCEEDED, "{}", NOW.plusSeconds(1));
    success.validateUpdateFrom(running);
    assertEquals(ShellJobStatus.SUCCEEDED, success.status());
    assertEquals(JobStatus.COMPLETED, success.toJobView().status());
    assertFalse(success.toJobView().stoppable());
    assertThrows(
        IllegalStateException.class, () -> success.finish(ShellJobStatus.FAILED, "{}", NOW));
    assertThrows(IllegalArgumentException.class, () -> running.validateUpdateFrom(success));
  }

  @Test
  void limitsTitleByCodePoints() {
    String boundary = "\uD83D\uDE00".repeat(200);
    assertEquals(boundary, ready(boundary).title());
    assertThrows(IllegalArgumentException.class, () -> ready(boundary + "a"));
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
  void projectsUnknownOutcome() {
    ShellJob running = ready().start(NOW);
    assertEquals(
        JobStatus.UNKNOWN, running.finish(ShellJobStatus.UNKNOWN, null, NOW).toJobView().status());
  }

  @Test
  void cancellationIsFirstWriterAndProjectsStopping() {
    ShellJob ready = ready().requestCancellation(JobCancelReason.USER, NOW);
    assertSame(ready, ready.requestCancellation(JobCancelReason.MODEL, NOW));
    assertThrows(IllegalStateException.class, () -> ready.start(NOW));
    assertEquals(
        ShellJobStatus.CANCELLED, ready.finish(ShellJobStatus.CANCELLED, null, NOW).status());
    ShellJob running = ready().start(NOW).requestCancellation(JobCancelReason.MODEL, NOW);
    assertEquals(JobStatus.STOPPING, running.toJobView().status());
    assertFalse(running.toJobView().stoppable());
    assertEquals(running.deadlineAt(), running.toJobView().deadlineAt());
    assertNull(running.toJobView().activity());
    assertEquals(
        ShellJobStatus.CANCELLED, running.finish(ShellJobStatus.SUCCEEDED, "{}", NOW).status());
    ShellJob completed = ready().start(NOW).finish(ShellJobStatus.SUCCEEDED, "{}", NOW);
    assertSame(completed, completed.requestCancellation(JobCancelReason.USER, NOW));
  }

  @Test
  void definitelyUnsentResetPreservesDeadlineAndCancellation() {
    ShellJob running = ready().start(NOW).requestCancellation(JobCancelReason.USER, NOW);
    ShellJob retry = running.notSent(NOW.plusSeconds(1));
    retry.validateUpdateFrom(running);
    assertEquals(ShellJobStatus.READY, retry.status());
    assertNull(retry.startedAt());
    assertEquals(running.deadlineAt(), retry.deadlineAt());
    assertEquals(JobCancelReason.USER, retry.cancelReason());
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
    assertThrows(
        IllegalArgumentException.class,
        () -> ready.validateUpdateFrom(ready(TestIds.id(25005L), "Build")));
    assertEquals(16, ShellJobLimits.PER_THREAD);
    assertEquals(32, ShellJobLimits.PER_ENVIRONMENT);
    assertEquals(NOW, ready.toJobView().startedAt());
  }
}
