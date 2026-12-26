package fun.fengwk.kkstudio.platform.harness.task;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;

import java.util.List;
import java.util.UUID;

class SubagentTurnAdmissionTest {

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
            .driver("builtin")
            .version(1L)
            .build();
    AgentRuntime runtime = new AgentRuntime(agent, ownerId, null, null, List.of(), null);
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
