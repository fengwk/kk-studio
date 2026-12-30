package fun.fengwk.kkstudio.harness.spi.work;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.work.WorkState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestWorkTypes;

import java.time.Instant;
import java.util.UUID;

/** 验证 Harness typed Work 与公共调度状态的映射及边界。 */
class WorkTest {

  private static final WorkTarget TARGET = new WorkTarget(WorkTargetType.THREAD, id(1L));
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final UUID TOKEN = TestIds.key(2L);

  @Test
  void mapsInitialStateWithoutEnvironment() {
    Work work = Work.from(TARGET, WorkState.initial(T0, null));
    assertEquals(TARGET, work.target());
    assertEquals(T0, work.availableAt());
    assertEquals(1L, work.wakeVersion());
    assertNull(work.leaseToken());
    assertNull(work.leaseUntil());
    assertNull(work.requiredEnvironmentId());
    assertThrows(NullPointerException.class, () -> Work.from(TARGET, null));
  }

  @Test
  void mapsLeaseAndEnvironmentFactsWithoutChangingThem() {
    EnvironmentId environment = EnvironmentId.of(id(3L));
    WorkTarget target = new WorkTarget(WorkTargetType.TOOL, id(4L));
    Instant until = T0.plusSeconds(30);
    Work work = Work.from(target, new WorkState(T0, 7L, TOKEN, until, environment.value()));
    assertEquals(target, work.target());
    assertEquals(T0, work.availableAt());
    assertEquals(7L, work.wakeVersion());
    assertEquals(TOKEN, work.leaseToken());
    assertEquals(until, work.leaseUntil());
    assertEquals(environment, work.requiredEnvironmentId());
  }

  @Test
  void rejectsInvalidRowFacts() {
    assertThrows(NullPointerException.class, () -> new Work(null, T0, 1L, null, null, null));
    assertThrows(NullPointerException.class, () -> new Work(TARGET, null, 1L, null, null, null));
    assertThrows(IllegalArgumentException.class, () -> new Work(TARGET, T0, 0L, null, null, null));
    assertThrows(IllegalArgumentException.class, () -> new Work(TARGET, T0, -1L, null, null, null));
    assertThrows(IllegalArgumentException.class, () -> new Work(TARGET, T0, 1L, TOKEN, null, null));
    assertThrows(IllegalArgumentException.class, () -> new Work(TARGET, T0, 1L, null, T0, null));
  }

  @Test
  void requiredEnvironmentIdAllowedOnlyForEnvironmentAffineTargets() {
    EnvironmentId environment = EnvironmentId.of(id(3L));
    var job = new WorkTarget(WorkTargetType.JOB, id(6L));
    var wait = new WorkTarget(WorkTargetType.JOB_WAIT, job.id());
    assertEquals(
        environment, new Work(job, T0, 1L, null, null, environment).requiredEnvironmentId());
    assertThrows(
        IllegalArgumentException.class, () -> new Work(wait, T0, 1L, null, null, environment));
    assertEquals(wait, new Work(wait, T0, 1L, null, null, null).target());
    WorkTarget modelTarget = new WorkTarget(TestWorkTypes.MODEL, id(4L));
    assertThrows(
        IllegalArgumentException.class, () -> new Work(TARGET, T0, 1L, null, null, environment));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Work(modelTarget, T0, 1L, null, null, environment));
    assertEquals(
        environment,
        new Work(new WorkTarget(WorkTargetType.TOOL, id(5L)), T0, 1L, null, null, environment)
            .requiredEnvironmentId());
  }
}
