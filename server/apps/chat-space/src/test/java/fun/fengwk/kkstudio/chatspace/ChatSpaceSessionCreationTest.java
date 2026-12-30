package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Kind;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.Reservation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCreations.State;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

class ChatSpaceSessionCreationTest {
  private static final UUID KEY = new UUID(0, 1);
  private static final Long THREAD = 9007199254740993L;
  private static final ChatSpaceSessionCreateDTO REQUEST =
      new ChatSpaceSessionCreateDTO("empty", null, 3L, "/repo", WorkspaceMode.EXISTING, 4L, null);
  private final ChatSpaceCreations creations = mock(ChatSpaceCreations.class);
  private final SessionCwdProbe probe = mock(SessionCwdProbe.class);
  private final TurnPreparation preparation = mock(TurnPreparation.class);
  private final HarnessCommandAcceptanceOrchestrator acceptance =
      mock(HarnessCommandAcceptanceOrchestrator.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final Reservation reservation =
      new Reservation(
          2L,
          1L,
          Kind.SESSION,
          2L,
          KEY,
          "a".repeat(64),
          5L,
          THREAD,
          new UUID(0, 2),
          Instant.MAX,
          State.PREPARING,
          null);
  private final JdbcClient.StatementSpec statement =
      mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
  private ChatSpaceSessionCreation service;

  @BeforeEach
  void setup() {
    when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    var access = mock(SpaceAccess.class);
    var env = new SpaceAccess.Asset(AssetKind.ENVIRONMENT, 3L);
    var agent = new SpaceAccess.Asset(AssetKind.AGENT, 4L);
    when(access.lockUse(1L, 2L, List.of(env, agent), true))
        .thenReturn(
            List.of(
                new SpaceAccess.Qualification(env, 1L, SpaceAccess.Source.OWNED),
                new SpaceAccess.Qualification(agent, 1L, SpaceAccess.Source.OWNED)));
    var agents = mock(AgentRuntimeReader.class);
    var definition = mock(Agent.class);
    when(definition.id()).thenReturn(4L);
    when(definition.ownerUserId()).thenReturn(1L);
    when(definition.config()).thenReturn(mock(AgentConfig.Builtin.class));
    var runtime = new AgentRuntime(definition, null, null, List.of(), null);
    when(agents.resolve(4L, null)).thenReturn(runtime);
    var auth = mock(HarnessTurnAuthorization.class);
    when(auth.lockNewSession(1L, 2L, 3L, "/repo", 4L))
        .thenReturn(new HarnessTurnAuthorization.Grant(1L, new Placement(3L, 1L, "/repo"), 2L));
    when(creations.reserve(
            eq(2L), eq(1L), eq(Kind.SESSION), eq(2L), eq(KEY), anyString(), isNull(), isNull()))
        .thenReturn(reservation);
    var jdbc = mock(JdbcClient.class);
    when(jdbc.sql(anyString())).thenReturn(statement);
    rows(statement, Long.class, 6L);
    rows(statement, Integer.class, 0);
    service =
        new ChatSpaceSessionCreation(
            mock(ChatSpaceService.class),
            probe,
            access,
            auth,
            agents,
            preparation,
            acceptance,
            null,
            null,
            jdbc,
            transactions,
            mock(EnvironmentHostQueries.class),
            null,
            null,
            null,
            null,
            creations);
  }

  @SuppressWarnings("unchecked")
  private static <T> void rows(JdbcClient.StatementSpec statement, Class<T> type, T result) {
    JdbcClient.MappedQuerySpec<T> query = mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(type)).thenReturn(query);
    when(query.single()).thenReturn(result);
  }

  @Test
  void commitsReservationBeforeProbeAndUsesReservedTargetWithoutOpeningTurn() {
    when(probe.probe(EnvironmentId.of(3L), "/repo"))
        .thenReturn(new HostStamp(EnvironmentId.of(3L), new UUID(0, 3)));
    var guards = new ArrayList<Long>();
    var admitted = new ArrayList<Long>();
    var result = service.create(1L, 2L, KEY, REQUEST, guards::add, admitted::add);
    assertEquals(new ChatSpaceSessionCreatedDTO(5L, THREAD), result);
    assertEquals(List.of(THREAD, THREAD), guards);
    assertEquals(List.of(THREAD), admitted);
    var order = inOrder(creations, transactions, probe, acceptance);
    order
        .verify(creations)
        .reserve(
            eq(2L), eq(1L), eq(Kind.SESSION), eq(2L), eq(KEY), anyString(), isNull(), isNull());
    order.verify(transactions).commit(any());
    order.verify(probe).probe(EnvironmentId.of(3L), "/repo");
    order
        .verify(acceptance)
        .createSession(eq(5L), eq(THREAD), eq("empty"), any(), isNull(), any(), isNull(), eq(2L));
    order.verify(creations).markAccepted(reservation);
    order.verify(transactions).commit(any());
    verifyNoInteractions(preparation);
  }

  @Test
  void replayRequiresVisiblePlacementAndDoesNotRepeatAdmission() {
    var accepted =
        new Reservation(
            2L,
            1L,
            Kind.SESSION,
            2L,
            KEY,
            reservation.requestHash(),
            5L,
            THREAD,
            null,
            null,
            State.ACCEPTED,
            null);
    // reserve locks the visible placement; the PostgreSQL replay test moves it to trash and back.
    var hidden = DomainException.notFound("session");
    when(creations.reserve(
            eq(2L), eq(1L), eq(Kind.SESSION), eq(2L), eq(KEY), anyString(), isNull(), isNull()))
        .thenReturn(accepted)
        .thenThrow(hidden);
    var guards = new ArrayList<Long>();
    var admitted = new ArrayList<Long>();
    assertEquals(
        new ChatSpaceSessionCreatedDTO(5L, THREAD),
        service.create(1L, 2L, KEY, REQUEST, guards::add, admitted::add));
    assertEquals(List.of(THREAD), guards);
    assertEquals(List.of(), admitted);
    assertSame(
        hidden,
        assertThrows(
            DomainException.class,
            () -> service.create(1L, 2L, KEY, REQUEST, guards::add, admitted::add)));
    assertEquals(List.of(THREAD), guards);
    assertEquals(List.of(), admitted);
    verifyNoInteractions(probe, preparation, acceptance);
  }

  @Test
  void abortsRejectedDirectoryBeforeHostWrites() {
    when(probe.probe(EnvironmentId.of(3L), "/repo"))
        .thenThrow(DomainException.validation("cwd", "invalid"));
    assertThrows(DomainException.class, () -> service.create(1L, 2L, KEY, REQUEST));
    verify(creations).markAborted(reservation);
    verifyNoInteractions(preparation, acceptance);
  }
}
