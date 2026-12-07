package fun.fengwk.kkstudio.platform.harness.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.CatalogAgentSnapshotAdapter;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** The preparation boundary keeps host I/O between committed authorization phases. */
class HarnessTurnSubmissionServiceTest {
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID THREAD = UUID.randomUUID();
  private static final UUID KEY = UUID.randomUUID();
  private static final UUID HEAD = UUID.randomUUID();
  private static final UUID AGENT_ID = UUID.randomUUID();
  private static final UUID SESSION_ID = UUID.randomUUID();

  private HarnessTurnAuthorization authorization;
  private SessionInitialSettings settings;
  private HarnessCommandAcceptanceOrchestrator acceptance;
  private TurnPreparation turnPreparation;
  private TurnStartProbe probe;
  private TurnPreparation.Selection selection;
  private TurnPreparation.Prepared prepared;
  private HarnessTurnSubmissionService service;
  private TurnIdentity.AgentSnapshot snapshot;
  private AtomicInteger authorizationLocks;
  private AtomicBoolean authorizationLockHeld;

  @BeforeEach
  void setUp() throws SQLException {
    var connection = mock(Connection.class);
    when(connection.getAutoCommit()).thenReturn(true);
    when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
    var transactions =
        new DataSourceTransactionManager(new SingleConnectionDataSource(connection, true));

    authorization = mock(HarnessTurnAuthorization.class);
    settings = mock(SessionInitialSettings.class);
    acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    turnPreparation = mock(TurnPreparation.class);
    selection = mock(TurnPreparation.Selection.class);
    prepared = mock(TurnPreparation.Prepared.class);
    probe = mock(TurnStartProbe.class);
    when(probe.replayOrCheckHead(THREAD, KEY, HEAD)).thenReturn(false);
    snapshot = snapshot("v1", "{}");
    var grant = new HarnessTurnAuthorization.Grant(ACTOR, null, "grant");
    when(selection.agent()).thenReturn(snapshot);
    when(selection.authorizationSource()).thenReturn(grant.authorizationSource());
    authorizationLocks = new AtomicInteger();
    authorizationLockHeld = new AtomicBoolean();
    when(authorization.lockStart(ACTOR, THREAD, AGENT_ID))
        .thenAnswer(
            call -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              authorizationLocks.incrementAndGet();
              authorizationLockHeld.set(true);
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                      authorizationLockHeld.set(false);
                    }
                  });
              return grant;
            });
    when(settings.resolve(AGENT_ID, ACTOR, null)).thenReturn(snapshot);
    when(turnPreparation.select(
            eq(TurnPreparation.Purpose.MESSAGE),
            eq(ACTOR),
            eq(new TurnPreparation.Target(SESSION_ID, THREAD)),
            eq("grant"),
            eq(null),
            any()))
        .thenAnswer(
            call -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              return selection;
            });
    when(turnPreparation.prepare(selection))
        .thenAnswer(
            call -> {
              // The first authorization transaction has committed before host preparation.
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              assertFalse(authorizationLockHeld.get());
              assertEquals(1, authorizationLocks.get());
              return prepared;
            });
    when(turnPreparation.freeze(prepared, selection)).thenReturn(snapshot);
    when(acceptance.submitTurn(any(), any(), any()))
        .thenReturn(new TurnReceipt(UUID.randomUUID(), THREAD, 1, UUID.randomUUID()));

    HarnessRuntime runtime = mock(HarnessRuntime.class);
    when(runtime.findThreadSessionId(THREAD)).thenReturn(Optional.of(SESSION_ID));
    service =
        new HarnessTurnSubmissionService(
            runtime,
            authorization,
            mock(CatalogAgentSnapshotAdapter.class),
            settings,
            acceptance,
            mock(ModelImageCountLimitResolver.class),
            transactions,
            turnPreparation,
            probe);
  }

  @Test
  void callsHostBetweenAuthorizationTransactionsAndAcceptsAfterRecheck() {
    var receipt = service.submit(ACTOR, submission());

    assertEquals(1, receipt.commandSequence());
    verify(turnPreparation).prepare(selection);
    verify(turnPreparation).freeze(prepared, selection);
    assertEquals(2, authorizationLocks.get());
    verify(acceptance).submitTurn(any(), any(), any());
  }

  @Test
  void hostOfflineStopsSubmissionAfterTheFirstTransaction() {
    doThrow(DomainException.unavailable("AGENT_CONTEXT_UNAVAILABLE", "offline"))
        .when(turnPreparation)
        .prepare(selection);

    DomainException error =
        assertThrows(DomainException.class, () -> service.submit(ACTOR, submission()));

    assertEquals("AGENT_CONTEXT_UNAVAILABLE", error.reason());
    assertEquals(1, authorizationLocks.get());
    verify(acceptance, never()).submitTurn(any(), any(), any());
  }

  @Test
  void replayReturnsAcceptanceReceiptWithoutPreparingHost() {
    when(probe.replayOrCheckHead(THREAD, KEY, HEAD)).thenReturn(true);

    var receipt = service.submit(ACTOR, submission());

    assertEquals(1, receipt.commandSequence());
    verify(probe).replayOrCheckHead(THREAD, KEY, HEAD);
    verify(turnPreparation)
        .select(
            TurnPreparation.Purpose.MESSAGE,
            ACTOR,
            new TurnPreparation.Target(SESSION_ID, THREAD),
            "grant",
            null,
            snapshot);
    verify(turnPreparation, never()).prepare(any());
    verify(turnPreparation, never()).freeze(any(), any());
    verify(acceptance).submitTurn(any(), any(), any());
  }

  @Test
  void changedAgentConfigurationStopsSubmissionAfterHostPreparation() {
    var changed = snapshot("v2", "{\"changed\":true}");
    var current = mock(TurnPreparation.Selection.class);
    when(settings.resolve(AGENT_ID, ACTOR, null)).thenReturn(snapshot, changed);
    when(turnPreparation.select(
            eq(TurnPreparation.Purpose.MESSAGE),
            eq(ACTOR),
            eq(new TurnPreparation.Target(SESSION_ID, THREAD)),
            eq("grant"),
            eq(null),
            eq(changed)))
        .thenReturn(current);
    when(turnPreparation.freeze(prepared, current))
        .thenThrow(DomainException.conflict("TURN_SELECTION_CHANGED", "changed"));

    DomainException error =
        assertThrows(DomainException.class, () -> service.submit(ACTOR, submission()));

    assertEquals("TURN_SELECTION_CHANGED", error.reason());
    assertEquals(2, authorizationLocks.get());
    verify(turnPreparation).prepare(selection);
    verify(acceptance, never()).submitTurn(any(), any(), any());
  }

  private static HarnessRuntimeRequestMapper.TurnSubmission submission() {
    return new HarnessRuntimeRequestMapper.TurnSubmission(
        THREAD,
        KEY,
        HEAD,
        AGENT_ID,
        null,
        null,
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))));
  }

  private static TurnIdentity.AgentSnapshot snapshot(String version, String parameters) {
    BranchSettings branchSettings = HarnessRuntimeTestFixtures.settings();
    return new TurnIdentity.AgentSnapshot(
        AGENT_ID, ACTOR, version, "builtin", branchSettings, parameters);
  }
}
