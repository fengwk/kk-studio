package fun.fengwk.kkstudio.harness.spi.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.work.WorkState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** 验证处理器共用骨架的所有权入口与生命周期；guard 的并发算法由其已有测试验证。 */
class ClaimedExecutionSupportTest {

  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
  private static final ProcessorLeaseConfig LEASE =
      new ProcessorLeaseConfig(Duration.ofSeconds(60), Duration.ofSeconds(10));

  private final HarnessStore store = mock(HarnessStore.class);
  private final HarnessStore.Transaction tx = mock(HarnessStore.Transaction.class);
  private final WorkStore work = mock(WorkStore.class);
  private final ClaimedWork claim =
      new ClaimedWork(
          new WorkTarget(WorkTargetType.TOOL, TestIds.id(201)),
          1,
          UUID.randomUUID(),
          NOW.plusSeconds(60));
  private final ClaimedExecutionSupport<ClaimAdmissionGuard.GuardedExecution> support =
      new ClaimedExecutionSupport<>(store, WorkTargetType.TOOL);

  private void transactions() {
    when(tx.work()).thenReturn(work);
    when(store.transaction(any()))
        .thenAnswer(
            invocation -> {
              Function<HarnessStore.Transaction, ?> callback = invocation.getArgument(0);
              return callback.apply(tx);
            });
  }

  @Test
  void rechecksOwnershipBeforeRegisteringAnExecution() {
    // 第一次校验通过但原子准入复核失权时，不得登记 execution。
    transactions();
    when(work.lockClaimed(claim)).thenReturn(Optional.of(ownedWork()), Optional.empty());
    assertNull(support.admit(claim));
    assertFalse(support.hasActiveExecution());
    verify(work, times(2)).lockClaimed(claim);
  }

  @Test
  void registeredExecutionCanBeReleasedOrCancelledAndCloseRejectsNewClaims() {
    // 只由注册的 execution 决定 active，取消与关闭委托 abandon，绝不写 invocation 状态。
    transactions();
    when(work.lockClaimed(claim)).thenReturn(Optional.of(ownedWork()));
    ClaimAdmissionGuard.GuardedExecution execution =
        mock(ClaimAdmissionGuard.GuardedExecution.class);
    when(execution.claim()).thenReturn(claim);
    try (var ticket = support.admit(claim)) {
      assertTrue(ticket.attach(execution));
      assertSame(execution, support.execution(claim.target().id()));
      assertTrue(support.hasActiveExecution());
      support.release(execution);
      assertFalse(support.hasActiveExecution());
    }
    try (var ticket = support.admit(claim)) {
      assertTrue(ticket.attach(execution));
      assertTrue(support.cancel(claim.target().id()));
      assertFalse(support.hasActiveExecution());
      verify(execution).abandon();
    }
    support.close();
    assertTrue(support.isClosed());
    assertThrows(IllegalStateException.class, () -> support.admit(claim));
  }

  @Test
  void handoverAbandonsEveryExecutionBeforeReleasingItsClaim() {
    // 先放弃再释放：释放后其他节点可能立即接手，本地 execution 此时必须已经失权。一个 claim 释放失败不影响其余 claim。
    transactions();
    ClaimedWork other =
        new ClaimedWork(
            new WorkTarget(WorkTargetType.TOOL, TestIds.id(202)),
            1,
            UUID.randomUUID(),
            NOW.plusSeconds(60));
    List<ClaimedWork> released = new ArrayList<>();
    Set<ClaimAdmissionGuard.GuardedExecution> abandoned = new HashSet<>();
    for (ClaimedWork claimed : List.of(claim, other)) {
      when(work.lockClaimed(claimed)).thenReturn(Optional.of(ownedWork()));
      ClaimAdmissionGuard.GuardedExecution execution =
          mock(ClaimAdmissionGuard.GuardedExecution.class);
      when(execution.claim()).thenReturn(claimed);
      doAnswer(invocation -> abandoned.add(execution)).when(execution).abandon();
      when(work.release(claimed))
          .thenAnswer(
              invocation -> {
                assertTrue(abandoned.contains(execution));
                released.add(claimed);
                if (released.size() == 1) {
                  throw new IllegalStateException("database unavailable");
                }
                return true;
              });
      try (var ticket = support.admit(claimed)) {
        assertTrue(ticket.attach(execution));
      }
    }

    support.handover();

    assertEquals(Set.of(claim, other), Set.copyOf(released));
    assertFalse(support.hasActiveExecution());
    assertTrue(support.isClosed());
    support.handover();
    assertEquals(2, released.size());
  }

  @Test
  void leaseMarginUsesTheCallerTransaction() {
    // 续租直接委托传入事务，不读取 JVM 时钟，也不另开事务。
    transactions();
    support.ensureLeaseMargin(tx, claim, LEASE);
    verify(work).renew(claim, LEASE.leaseDuration());
  }

  private Work ownedWork() {
    return Work.from(
        claim.target(),
        WorkState.initial(NOW, null).claim(NOW, claim.leaseToken(), claim.leaseUntil()));
  }
}
