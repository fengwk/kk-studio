package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Kind;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Reservation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.State;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionDirectoryProbe;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

class ChatSpaceForksTest {
  private final SpaceAccess access = mock();
  private final ChatSpaceCreations creations = mock();
  private final EnvironmentHostQueries hosts = mock();
  private final HostWorkspace workspace = mock();
  private final ObjectProvider<HostWorkspace> provider = mock();
  private final HarnessRuntime harness = mock();
  private final HarnessCommandAcceptanceOrchestrator acceptance = mock();
  private final PlatformTransactionManager transactions = mock();
  private final ChatSpaceForks forks =
      new ChatSpaceForks(
          access,
          mock(ChatSpaceService.class),
          mock(SessionDirectoryProbe.class),
          acceptance,
          mock(JdbcClient.class),
          transactions,
          hosts,
          provider,
          harness,
          mock(ThreadOperationAdmission.class),
          creations);
  private final UUID key = new UUID(0, 1);
  private final ChatSpaceForks.Request request =
      new ChatSpaceForks.Request(3L, 4L, 5L, "Fork", 6L, null, WorkspaceMode.MANAGED, null);
  private final Long session = 9007199254740993L;
  private final Long thread = 9007199254740994L;

  @BeforeEach
  void setup() {
    when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    when(access.visiblePlacement(1L, 3L)).thenReturn(Optional.of(new Placement(7L, 6L, null)));
  }

  @Test
  void replayOnlyReturnsVisibleOriginalTargetWithoutPreparingOrCopying() {
    when(creations.reserve(2L, 1L, Kind.FORK, 2L, key, request.hash("Fork"), null, 6L))
        .thenReturn(
            new Reservation(
                2L,
                1L,
                Kind.FORK,
                2L,
                key,
                request.hash("Fork"),
                session,
                thread,
                null,
                null,
                State.ACCEPTED,
                null));
    when(access.visiblePlacement(1L, session))
        .thenReturn(Optional.of(new Placement(2L, 6L, null)))
        .thenReturn(Optional.empty());
    assertEquals(new ChatSpaceForks.Created(session, thread), forks.create(1L, 2L, key, request));
    assertThrows(DomainException.class, () -> forks.create(1L, 2L, key, request));
    verify(access, times(2)).lockFork(1L, 7L, 3L, 2L, 6L);
    verifyNoInteractions(hosts, provider, harness, acceptance);
  }

  @Test
  void uncertainPreparationLeavesReservationAndRetryCannotRepeatHostCall() {
    var reservation =
        new Reservation(
            2L,
            1L,
            Kind.FORK,
            2L,
            key,
            request.hash("Fork"),
            session,
            thread,
            new UUID(0, 2),
            Instant.MAX,
            State.PREPARING,
            null);
    when(creations.reserve(2L, 1L, Kind.FORK, 2L, key, request.hash("Fork"), null, 6L))
        .thenReturn(reservation)
        .thenThrow(DomainException.conflict("PREPARING", "pending"));
    ThreadState source = mock();
    when(source.parentThreadId()).thenReturn(null);
    when(source.id()).thenReturn(4L);
    when(source.rootThreadId()).thenReturn(4L);
    when(source.kind()).thenReturn(ThreadKind.USER);
    when(source.sessionId()).thenReturn(3L);
    when(harness.findThreadState(4L)).thenReturn(Optional.of(source));
    when(harness.isTurnEndOnPath(4L, 5L)).thenReturn(true);
    var stamp = new HostStamp(EnvironmentId.of(6L), new UUID(0, 3));
    when(hosts.ready(stamp.environmentId())).thenReturn(Optional.of(stamp));
    when(provider.getIfAvailable()).thenReturn(workspace);
    when(workspace.available(stamp)).thenReturn(true);
    var target = new HostWorkspace.Target(stamp, session, thread);
    when(workspace.prepare(target)).thenThrow(new IllegalStateException("lost reply"));
    try (var groups = mockStatic(ChatSpaceGroups.class)) {
      groups.when(() -> ChatSpaceGroups.resolve(any(), eq(2L), isNull())).thenReturn(8L);
      assertThrows(IllegalStateException.class, () -> forks.create(1L, 2L, key, request));
      assertThrows(DomainException.class, () -> forks.create(1L, 2L, key, request));
    }
    var order = inOrder(transactions, workspace);
    order.verify(transactions).commit(any());
    order.verify(workspace).prepare(target);
    verify(workspace).prepare(any());
    verify(creations, never()).markAborted(any());
    verify(creations, never()).markAccepted(any());
    verifyNoInteractions(acceptance);
  }
}
