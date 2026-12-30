package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadHistory;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** The preparation boundary keeps host I/O between committed authorization phases. */
class HarnessTurnSubmissionServiceTest {
  private static final Long ACTOR = nextTestId();
  private static final Long THREAD = nextTestId();
  private static final UUID KEY = UUID.randomUUID();
  private static final Long HEAD = nextTestId();
  private static final Long AGENT_ID = nextTestId();
  private static final Long SESSION_ID = nextTestId();
  private static final Long SPACE_ID = nextTestId();
  private static final TurnIdentity.Placement PLACEMENT =
      new TurnIdentity.Placement(nextTestId(), ACTOR, "/workspace");
  private static final String PREPARATION = "{\"prepared\":true}";

  private HarnessTurnAuthorization authorization;
  private HarnessRuntime runtime;
  private AgentRuntimeReader agents;
  private HarnessCommandAcceptanceOrchestrator acceptance;
  private TurnPreparation turnPreparation;
  private TurnStartProbe probe;
  private TurnPreparation.Selection selection;
  private TurnPreparation.Prepared prepared;
  private HarnessTurnSubmissionService service;
  private ThreadOperationAdmission threadOperations;
  private AgentRuntime runtimeAgent;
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
    agents = mock(AgentRuntimeReader.class);
    acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    turnPreparation = mock(TurnPreparation.class);
    selection = mock(TurnPreparation.Selection.class);
    prepared = mock(TurnPreparation.Prepared.class);
    probe = mock(TurnStartProbe.class);
    threadOperations = mock(ThreadOperationAdmission.class);
    when(probe.replayOrCheckHead(THREAD, CommandKeyKind.EXTERNAL, KEY, HEAD)).thenReturn(false);
    runtimeAgent = runtimeAgent(1L);
    var grant = new HarnessTurnAuthorization.Grant(ACTOR, PLACEMENT, SPACE_ID);
    when(selection.agent()).thenReturn(runtimeAgent);
    when(selection.spaceId()).thenReturn(grant.spaceId());
    when(selection.placement()).thenReturn(grant.placement());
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
    when(agents.resolve(AGENT_ID, null)).thenReturn(runtimeAgent);
    when(turnPreparation.select(
            eq(TurnPreparation.Purpose.MESSAGE),
            eq(ACTOR),
            eq(new TurnPreparation.Target(SESSION_ID, THREAD)),
            eq(SPACE_ID),
            eq(PLACEMENT),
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
    when(turnPreparation.freeze(prepared, selection)).thenReturn(PREPARATION);
    when(acceptance.submitTurn(any(), any(), any()))
        .thenReturn(new TurnReceipt(nextTestId(), THREAD, 1, nextTestId()));

    runtime = mock(HarnessRuntime.class);
    when(runtime.findThreadSessionId(THREAD)).thenReturn(Optional.of(SESSION_ID));
    service =
        new HarnessTurnSubmissionService(
            runtime,
            authorization,
            agents,
            acceptance,
            mock(ModelImageCountLimitResolver.class),
            transactions,
            turnPreparation,
            probe,
            threadOperations);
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
    when(probe.replayOrCheckHead(THREAD, CommandKeyKind.EXTERNAL, KEY, HEAD)).thenReturn(true);

    var receipt = service.submit(ACTOR, submission());

    assertEquals(1, receipt.commandSequence());
    verify(probe).replayOrCheckHead(THREAD, CommandKeyKind.EXTERNAL, KEY, HEAD);
    verify(turnPreparation)
        .select(
            TurnPreparation.Purpose.MESSAGE,
            ACTOR,
            new TurnPreparation.Target(SESSION_ID, THREAD),
            SPACE_ID,
            PLACEMENT,
            runtimeAgent);
    verify(turnPreparation, never()).prepare(any());
    verify(turnPreparation, never()).freeze(any(), any());
    verify(acceptance).submitTurn(any(), any(), any());
  }

  @Test
  void changedAgentConfigurationStopsSubmissionAfterHostPreparation() {
    var changed = runtimeAgent(2L);
    var current = mock(TurnPreparation.Selection.class);
    when(agents.resolve(AGENT_ID, null)).thenReturn(runtimeAgent, changed);
    when(turnPreparation.select(
            eq(TurnPreparation.Purpose.MESSAGE),
            eq(ACTOR),
            eq(new TurnPreparation.Target(SESSION_ID, THREAD)),
            eq(SPACE_ID),
            eq(PLACEMENT),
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

  @Test
  void appendReplayReturnsOriginalReceiptWithoutResolvingCurrentModel() {
    Long controlId = nextTestId();
    TurnIdentity target =
        new TurnIdentity(
            nextTestId(),
            ACTOR,
            Long.valueOf(999L),
            new TurnIdentity.AgentRef(AGENT_ID, ACTOR, "builtin"),
            null,
            List.of(),
            0);
    TurnCommand.Append append =
        new TurnCommand.Append(
            THREAD,
            ACTOR,
            KEY,
            controlId,
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))));
    TurnReceipt receipt = new TurnReceipt(SESSION_ID, THREAD, 7, controlId);
    when(runtime.findAcceptedAppendAuthorization(append)).thenReturn(Optional.of(target));
    when(acceptance.submitTurn(append, null, target)).thenReturn(receipt);

    TurnReceipt replay = service.submit(ACTOR, appendSubmission(controlId));

    assertEquals(receipt, replay);
    verify(authorization).lockActive(ACTOR, THREAD, target);
    verify(acceptance).submitTurn(append, null, target);
    verify(runtime, never()).findCurrentSettings(any());
    verify(agents, never()).readCurrent(any(), any(), any());
    verify(agents, never()).readCurrentAgent(any(), any());
  }

  @Test
  void changedAppendRequestRejectsBeforeResolvingCurrentModel() {
    Long controlId = nextTestId();
    TurnCommand.Append append =
        new TurnCommand.Append(
            THREAD,
            ACTOR,
            KEY,
            controlId,
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))));
    when(runtime.findAcceptedAppendAuthorization(append)).thenReturn(Optional.empty());
    doThrow(DomainException.conflict("IDEMPOTENCY_KEY_REUSED", "key does not match"))
        .when(runtime)
        .rejectAppendKeyReuse(append);

    DomainException error =
        assertThrows(
            DomainException.class, () -> service.submit(ACTOR, appendSubmission(controlId)));

    assertEquals("IDEMPOTENCY_KEY_REUSED", error.reason());
    verify(runtime, never()).findActiveTurn(any());
    verify(agents, never()).readCurrent(any(), any(), any());
    verify(agents, never()).readCurrentAgent(any(), any());
  }

  @Test
  void idleCompactionQualifiesCurrentAgentWithoutResolvingDefaultModel() {
    ThreadState thread = seedCompactionHistory();
    when(agents.resolve(AGENT_ID, null))
        .thenThrow(DomainException.validation("agent", "default model is unavailable"));
    CompactThreadResult result =
        new CompactThreadResult(thread, nextTestId(), nextTestId(), nextTestId());
    when(runtime.compactThread(any(CompactThreadCommand.Idle.class))).thenReturn(result);

    assertEquals(result, service.compactIdle(ACTOR, THREAD, HEAD));

    verify(agents, times(2)).readCurrentAgent(AGENT_ID, ACTOR);
    verify(agents, never()).resolve(eq(AGENT_ID), any());
    verify(runtime).compactThread(any(CompactThreadCommand.Idle.class));
  }

  @Test
  void mergeAcceptanceWrapsDedicatedSubmissionInsideTransaction() {
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("merge")));
    TurnReceipt expected = new TurnReceipt(SESSION_ID, THREAD, 4, nextTestId());
    when(acceptance.submitTurn(any(), any(), any())).thenReturn(expected);
    AtomicBoolean callbackCalled = new AtomicBoolean();

    service.submitWorkspaceMerge(
        ACTOR,
        THREAD,
        KEY,
        HEAD,
        AGENT_ID,
        null,
        message,
        submission -> {
          assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
          assertEquals(expected, submission.get());
          callbackCalled.set(true);
        });

    assertTrue(callbackCalled.get());
    verify(acceptance).submitTurn(any(TurnCommand.Start.class), any(), isNull());
  }

  @Test
  void mergeAcceptanceRunsOnReplayAndCanSkipOrRejectBeforeTurnAdmission() {
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("merge")));
    when(probe.replayOrCheckHead(THREAD, CommandKeyKind.MERGE, KEY, HEAD)).thenReturn(true);

    service.submitWorkspaceMerge(
        ACTOR,
        THREAD,
        KEY,
        HEAD,
        AGENT_ID,
        null,
        message,
        submission -> {
          assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
          // Already-recorded merge receipt: do not invoke the admission supplier.
        });
    verify(acceptance, never()).submitTurn(any(), any(), any());

    DomainException rejected =
        assertThrows(
            DomainException.class,
            () ->
                service.submitWorkspaceMerge(
                    ACTOR,
                    THREAD,
                    KEY,
                    HEAD,
                    AGENT_ID,
                    null,
                    message,
                    submission -> {
                      throw DomainException.conflict("WORKSPACE_MERGE_NOT_ACTIVE", "stopped");
                    }));
    assertEquals("WORKSPACE_MERGE_NOT_ACTIVE", rejected.reason());
    verify(acceptance, never()).submitTurn(any(), any(), any());
  }

  @Test
  void occupiedThreadRejectsNewStartBeforeAcceptance() {
    doThrow(DomainException.conflict("WORKSPACE_OPERATION_CONFLICT", "occupied"))
        .when(threadOperations)
        .requireFree(THREAD);

    DomainException error =
        assertThrows(DomainException.class, () -> service.submit(ACTOR, submission()));

    assertEquals("WORKSPACE_OPERATION_CONFLICT", error.reason());
    verify(acceptance, never()).submitTurn(any(), any(), any());
    verify(turnPreparation, never()).freeze(any(), any());
    var order = inOrder(authorization, threadOperations);
    order.verify(authorization, times(2)).lockStart(ACTOR, THREAD, AGENT_ID);
    order.verify(threadOperations).requireFree(THREAD);
  }

  @Test
  void occupiedThreadRejectsIdleCompactionAfterQualification() {
    seedCompactionHistory();
    doThrow(DomainException.conflict("WORKSPACE_OPERATION_CONFLICT", "occupied"))
        .when(threadOperations)
        .requireFree(THREAD);

    DomainException error =
        assertThrows(DomainException.class, () -> service.compactIdle(ACTOR, THREAD, HEAD));

    assertEquals("WORKSPACE_OPERATION_CONFLICT", error.reason());
    verify(runtime, never()).compactThread(any());
  }

  @Test
  void executionCompactionRechecksSourceInBothTransactionsAndKeepsTheExpectedSpaceAndHead() {
    seedCompactionHistory();
    var target = mock(Target.class);
    when(target.actor()).thenReturn(ACTOR);
    when(target.threadId()).thenReturn(THREAD);
    when(target.space()).thenReturn(SPACE_ID);
    when(authorization.lockStart(ACTOR, THREAD, AGENT_ID, SPACE_ID))
        .thenReturn(new HarnessTurnAuthorization.Grant(ACTOR, PLACEMENT, SPACE_ID));
    var revoked = new AtomicBoolean();
    doAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              revoked.set(true);
              return prepared;
            })
        .when(turnPreparation)
        .prepare(selection);
    doAnswer(
            call -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              if (revoked.get()) {
                throw DomainException.notFound("source");
              }
              return null;
            })
        .when(target)
        .lockAndRecheck();

    var rejected =
        assertThrows(DomainException.class, () -> service.compactIdleForExecution(target, HEAD));
    assertEquals("source", rejected.resource());
    var order = inOrder(authorization, target, runtime, turnPreparation);
    order.verify(authorization).lockStart(ACTOR, THREAD, AGENT_ID, SPACE_ID);
    order.verify(target).lockAndRecheck();
    order.verify(runtime).checkManualCompactionStart(eq(THREAD), eq(HEAD), any());
    order.verify(turnPreparation).prepare(selection);
    order.verify(authorization).lockStart(ACTOR, THREAD, AGENT_ID, SPACE_ID);
    order.verify(target).lockAndRecheck();
    verify(runtime, never()).compactThread(any());
  }

  private ThreadState seedCompactionHistory() {
    ThreadState thread = mock(ThreadState.class);
    EntryPath path = mock(EntryPath.class);
    Entry head = mock(Entry.class);
    when(thread.id()).thenReturn(THREAD);
    when(thread.headEntryId()).thenReturn(HEAD);
    when(path.head()).thenReturn(head);
    when(head.id()).thenReturn(HEAD);
    when(path.entries()).thenReturn(List.of());
    when(path.baseSettings()).thenReturn(new BranchSettings(AGENT_ID, null));
    var history = new ThreadHistory(thread, path);
    when(runtime.getThreadHistory(THREAD)).thenReturn(history);
    when(runtime.getManualCompactionAgentId(THREAD)).thenReturn(Optional.of(AGENT_ID));
    when(agents.readCurrentAgent(AGENT_ID, ACTOR)).thenReturn(runtimeAgent);
    when(turnPreparation.select(
            eq(TurnPreparation.Purpose.COMPACTION),
            eq(ACTOR),
            eq(new TurnPreparation.Target(SESSION_ID, THREAD)),
            eq(SPACE_ID),
            eq(PLACEMENT),
            eq(runtimeAgent)))
        .thenReturn(selection);
    return thread;
  }

  private static HarnessRuntimeRequestMapper.TurnSubmission appendSubmission(Long controlId) {
    return new HarnessRuntimeRequestMapper.TurnSubmission(
        THREAD,
        KEY,
        null,
        null,
        null,
        controlId,
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))));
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

  private static AgentRuntime runtimeAgent(long version) {
    Agent agent =
        Agent.builder()
            .id(AGENT_ID)
            .ownerUserId(ACTOR)
            .name("fixture")
            .config(new AgentConfig.Builtin(nextTestId(), null, null, List.of()))
            .version(version)
            .build();
    return new AgentRuntime(agent, null, null, List.of(), null);
  }
}
