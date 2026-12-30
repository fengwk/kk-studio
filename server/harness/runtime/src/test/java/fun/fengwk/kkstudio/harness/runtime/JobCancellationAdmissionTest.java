package fun.fengwk.kkstudio.harness.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.Optional;
import java.util.function.Function;

class JobCancellationAdmissionTest {
  private final HarnessStore store = mock(HarnessStore.class);
  private final HarnessStore.Transaction tx =
      mock(HarnessStore.Transaction.class, RETURNS_DEEP_STUBS);
  private final ThreadJoin join = mock(ThreadJoin.class);
  private final ThreadState child = mock(ThreadState.class);
  private final Long parent = TestIds.id(25001L),
      job = TestIds.id(25002L),
      childId = TestIds.id(25003L),
      actor = TestIds.id(25004L);
  private final StopControl control =
      new StopControl(store, mock(DriverRegistry.class), ignored -> {});

  @BeforeEach
  void setup() {
    when(store.transaction(any()))
        .thenAnswer(
            call -> call.<Function<HarnessStore.Transaction, Object>>getArgument(0).apply(tx));
    when(tx.joins().find(job)).thenReturn(Optional.of(join));
    when(join.parentThreadId()).thenReturn(parent);
    when(join.childThreadId()).thenReturn(childId);
    when(join.delivery()).thenReturn(JoinDelivery.NOTIFY_PARENT);
    when(join.sourceCommandSequence()).thenReturn(1L);
    var identity = mock(TurnIdentity.class);
    when(identity.actorId()).thenReturn(actor);
    var command = mock(ThreadCommand.class);
    when(command.type()).thenReturn(ThreadCommandType.USER_MESSAGE);
    when(command.appliedEntryId()).thenReturn(null);
    when(command.payload())
        .thenReturn(new UserMessageCommandPayload(AgentMessage.user("task"), identity, null, null));
    when(tx.commands().find(childId, 1L)).thenReturn(Optional.of(command));
    when(tx.threads().find(childId)).thenReturn(Optional.of(child));
    when(child.executionControl()).thenReturn(ThreadExecutionControl.RUNNABLE);
  }

  @Test
  void frozenJoinAcceptsAnyTurnForItsActorWithoutWritesOrCallbacks() {
    when(join.matched()).thenReturn(true);
    control.cancelJob(
        parent,
        JobSource.KK,
        job.toString(),
        job,
        actor,
        TestIds.id(25005L),
        ignored -> {
          throw new AssertionError("no callback");
        });
    verify(tx, never()).nextId();
    verify(store, never()).afterCommit(any());
    assertThrows(
        DomainException.class,
        () ->
            control.cancelJob(
                parent,
                JobSource.KK,
                job.toString(),
                job,
                TestIds.id(25006L),
                TestIds.id(25007L),
                ignored -> {}));
  }

  @Test
  void stoppedChildIsAnAuthorizedNoOpEvenBeforeJoinFreezes() {
    when(child.executionControl()).thenReturn(ThreadExecutionControl.STOPPED);
    control.cancelJob(
        parent,
        JobSource.KK,
        job.toString(),
        job,
        actor,
        TestIds.id(25008L),
        ignored -> {
          throw new AssertionError("no callback");
        });
    verify(tx, never()).nextId();
  }

  @Test
  void rejectsCompactionForeignAndMissingJobsBeforeReadingSourceCommands() {
    when(join.delivery()).thenReturn(JoinDelivery.SETTLE_OWNER_TURN);
    assertJobNotFound();
    when(join.delivery()).thenReturn(JoinDelivery.NOTIFY_PARENT);
    when(join.parentThreadId()).thenReturn(TestIds.id(25010L));
    assertJobNotFound();
    when(tx.joins().find(job)).thenReturn(Optional.empty());
    var owner = mock(ThreadState.class);
    when(owner.id()).thenReturn(parent);
    when(tx.threads().lock(parent)).thenReturn(Optional.of(owner));
    when(tx.shellJobs().find(job)).thenReturn(Optional.empty());
    when(tx.commands().findByIdempotencyKey(eq(parent), any(), any())).thenReturn(Optional.empty());
    assertJobNotFound();
  }

  private void assertJobNotFound() {
    var error =
        assertThrows(
            DomainException.class,
            () ->
                control.cancelJob(
                    parent,
                    JobSource.KK,
                    job.toString(),
                    job,
                    actor,
                    TestIds.id(25009L),
                    ignored -> {}));
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
    assertEquals("job", error.resource());
    verify(tx.commands(), never()).find(childId, 1L);
  }

  @Test
  void identitylessSourceCannotBeCancelledEvenWhenFrozen() {
    when(join.matched()).thenReturn(true);
    var command = mock(ThreadCommand.class);
    when(command.type()).thenReturn(ThreadCommandType.USER_MESSAGE);
    when(command.appliedEntryId()).thenReturn(null);
    when(command.payload())
        .thenReturn(new UserMessageCommandPayload(AgentMessage.user("internal")));
    when(tx.commands().find(childId, 1L)).thenReturn(Optional.of(command));
    assertThrows(
        DomainException.class,
        () ->
            control.cancelJob(
                parent,
                JobSource.KK,
                job.toString(),
                job,
                actor,
                TestIds.id(25013L),
                ignored -> {}));
    verify(tx, never()).nextId();
  }
}
