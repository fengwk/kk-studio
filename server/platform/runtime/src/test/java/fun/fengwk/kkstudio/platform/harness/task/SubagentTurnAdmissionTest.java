package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;

import java.util.List;
import java.util.UUID;

class SubagentTurnAdmissionTest {

  @Test
  void commitRejectsRevokedDelegationBeforeFreezingOrStarting() {
    UUID root = UUID.randomUUID();
    UUID owner = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID childId = UUID.randomUUID();
    TurnIdentity parent =
        new TurnIdentity(
            UUID.randomUUID(),
            owner,
            space,
            new TurnIdentity.AgentRef(UUID.randomUUID(), owner, "builtin"),
            null,
            List.of(),
            UUID.randomUUID(),
            0);
    var child =
        new AgentRuntime(
            Agent.builder()
                .id(childId)
                .ownerUserId(owner)
                .config(new AgentConfig.Builtin(null, null, null, List.of()))
                .build(),
            null,
            null,
            List.of(),
            null);
    var target = new TurnPreparation.Target(UUID.randomUUID(), UUID.randomUUID());
    var selection =
        new TurnPreparation.Selection(
            TurnPreparation.Purpose.MESSAGE, owner, target, space, null, child, null, null);
    var prepared = new TurnPreparation.Prepared(selection, null, null, null, null, null);
    var authorization = mock(HarnessTurnAuthorization.class);
    var revoked = DomainException.conflict("TURN_AUTHORIZATION_CHANGED", "revoked");
    doThrow(revoked).when(authorization).lockDelegation(root, parent, childId);
    var reader = mock(AgentRuntimeReader.class);
    @SuppressWarnings("unchecked")
    ObjectProvider<AgentRuntimeReader> readers = mock(ObjectProvider.class);
    when(readers.getObject()).thenReturn(reader);
    var preparation = mock(TurnPreparation.class);
    var transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    var admission = new SubagentTurnAdmission(authorization, readers, preparation, transactions);

    assertSame(
        revoked,
        assertThrows(
            DomainException.class,
            () ->
                admission.commit(
                    root,
                    parent,
                    prepared,
                    (agent, json) -> {
                      throw new AssertionError("revoked task must not start");
                    })));
    verify(preparation, never()).freeze(any(), any());
  }

  @Test
  void parentAgentLookupDoesNotResolveItsDefaultModel() {
    UUID agentId = UUID.randomUUID();
    UUID ownerId = UUID.randomUUID();
    AgentRuntimeReader reader = mock(AgentRuntimeReader.class);
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    Agent agent =
        Agent.builder()
            .id(agentId)
            .ownerUserId(ownerId)
            .name("parent")
            .config(new AgentConfig.Builtin(null, null, null, List.of()))
            .version(1L)
            .build();
    AgentRuntime runtime = new AgentRuntime(agent, null, null, List.of(), null);
    when(reader.readCurrentAgent(agentId, ownerId)).thenReturn(runtime);
    @SuppressWarnings("unchecked")
    ObjectProvider<AgentRuntimeReader> readers = mock(ObjectProvider.class);
    when(readers.getObject()).thenReturn(reader);
    SubagentTurnAdmission admission =
        new SubagentTurnAdmission(
            mock(HarnessTurnAuthorization.class),
            readers,
            mock(TurnPreparation.class),
            transactions);

    assertSame(runtime, admission.currentAgent(agentId, ownerId));
    verify(reader).readCurrentAgent(agentId, ownerId);
    verify(reader, never()).readCurrent(any(), any(), any());
  }
}
