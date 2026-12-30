package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.matches;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Kind;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Reservation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.State;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleDefinition;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRun;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRunOutcome;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTarget;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Target;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

class ChatSpaceScheduleDispatcherOccurrenceTest {
  private final HarnessRuntime harness = mock();
  private final SpaceRelations relations = mock();
  private final ChatSpaceScheduleRepository repository = mock();
  private final ChatSpaceCreations creations = mock();
  private final ChatSpaceSessionCreation sessions = mock();
  private final ChatSpaceScheduleTargets targets = mock();
  private final TurnPreparation turns = mock();
  private final PlatformTransactionManager transactions = mock();
  private final UUID request = new UUID(0, 42);
  private final String occurrence = "manual:201:" + request;
  private final UUID key =
      UUID.nameUUIDFromBytes(("203:" + occurrence).getBytes(StandardCharsets.UTF_8));
  private final ScheduleTarget target =
      new ScheduleTarget(
          ScheduleTargetType.NEW_SESSION, null, null, 205L, "/work", WorkspaceMode.EXISTING);
  private final Grant grant = new Grant(201L, new Placement(205L, 201L, "/work"), 202L);
  private ChatSpaceScheduleDispatcher dispatcher;

  @BeforeEach
  void setup() {
    ChatSpaceService spaces = mock();
    when(spaces.requireMember(201L, 202L))
        .thenReturn(new ChatSpaceService.Space(202L, "space", null, null, 1));
    var schedule =
        new ScheduleDefinition(
            203L, 202L, "title", "message", true, null, "UTC", 201L, 204L, target, null, 1);
    when(repository.find(eq(202L), eq(203L), anyBoolean())).thenReturn(Optional.of(schedule));
    when(repository.now()).thenReturn(Instant.EPOCH, Instant.EPOCH.plusSeconds(30));
    when(targets.lockTarget(201L, 202L, null, 204L, target, false)).thenReturn(grant);
    when(targets.resolveAgent(204L, grant)).thenReturn(mock(AgentRuntime.class));
    when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    dispatcher =
        new ChatSpaceScheduleDispatcher(
            repository,
            spaces,
            relations,
            mock(),
            targets,
            sessions,
            mock(),
            mock(),
            mock(),
            turns,
            harness,
            mock(),
            mock(),
            mock(JdbcClient.class),
            transactions,
            mock(NotificationBus.class),
            mock(),
            creations,
            () -> 209L);
  }

  @Test
  void replayRejectsTrashedOutputWithoutReservingAgain() {
    var run =
        new ScheduleRun(
            209L, Instant.EPOCH, Instant.EPOCH, 201L, ScheduleRunOutcome.SUBMITTED, null, 207L);
    when(repository.findRun(203L, occurrence)).thenReturn(Optional.of(run));
    ThreadState state = mock();
    when(state.sessionId()).thenReturn(206L);
    when(harness.findThreadState(207L)).thenReturn(Optional.of(state));
    when(relations.lockPlacement(202L, 206L)).thenReturn(Optional.empty());
    assertThrows(DomainException.class, () -> dispatcher.run(201L, 202L, 203L, request));
    verify(relations).lockPlacement(202L, 206L);
    verifyNoInteractions(creations, sessions, turns);
  }

  @Test
  void pendingOccurrenceNeverPreparesOrOverwritesTheOwnersRun() {
    var pending = DomainException.conflict("PENDING", "pending");
    when(creations.reserve(
            eq(202L),
            eq(201L),
            eq(Kind.SCHEDULE),
            eq(203L),
            eq(key),
            matches("[0-9a-f]{64}"),
            isNull(),
            isNull()))
        .thenThrow(pending);
    for (int i = 0; i < 2; i++) {
      assertSame(
          pending,
          assertThrows(DomainException.class, () -> dispatcher.run(201L, 202L, 203L, request)));
    }
    verifyNoInteractions(sessions, turns);
    verify(repository, never()).insertRun(any(), any(), any());
  }

  @Test
  void lostReservationRollsBackAdmissionAfterAuthorizationRecheck() {
    var reservation =
        new Reservation(
            202L,
            201L,
            Kind.SCHEDULE,
            203L,
            key,
            "a".repeat(64),
            206L,
            207L,
            new UUID(0, 43),
            Instant.MAX,
            State.PREPARING,
            null);
    when(creations.reserve(
            eq(202L),
            eq(201L),
            eq(Kind.SCHEDULE),
            eq(203L),
            eq(key),
            anyString(),
            isNull(),
            isNull()))
        .thenReturn(reservation);
    when(targets.lockTarget(201L, 202L, null, 204L, target, false, "/work")).thenReturn(grant);
    var lost = DomainException.conflict("LEASE_LOST", "lost");
    doThrow(lost).when(creations).markAccepted(reservation);
    assertSame(
        lost, assertThrows(DomainException.class, () -> dispatcher.run(201L, 202L, 203L, request)));
    var order = inOrder(transactions, creations, sessions, targets, turns);
    order
        .verify(turns)
        .select(
            any(), eq(201L), eq(new Target(206L, 207L)), eq(202L), eq(grant.placement()), any());
    order.verify(transactions).commit(any());
    order.verify(sessions).requireCwd(205L, "/work");
    order.verify(targets).lockTarget(201L, 202L, null, 204L, target, false, "/work");
    order.verify(creations).markAccepted(reservation);
    order.verify(transactions).rollback(any());
    verifyNoMoreInteractions(sessions);
    verify(creations, never()).markAborted(any());
    verify(repository, never()).insertRun(any(), any(), any());
  }
}
