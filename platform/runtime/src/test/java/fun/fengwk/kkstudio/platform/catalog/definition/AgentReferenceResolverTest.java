package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.List;

/** Agent reference resolution preserves missing-Agent and stable subagent lock behavior. */
class AgentReferenceResolverTest {

  @Test
  void rejectsMissingAgentReference() {
    AgentReferenceResolver resolver = new AgentReferenceResolver(mock(AgentRepository.class));

    assertThrows(DomainException.class, () -> resolver.requireAgent("missing"));
  }

  @Test
  void locksUpdatedAgentAndSubagentsInCanonicalOrder() {
    AgentRepository definitions = mock(AgentRepository.class);
    Agent target = Agent.builder().name("middle").build();
    Agent alpha = Agent.builder().name("alpha").build();
    Agent omega = Agent.builder().name("omega").build();
    when(definitions.getByNameForUpdate("alpha")).thenReturn(alpha);
    when(definitions.getByNameForUpdate("middle")).thenReturn(target);
    when(definitions.getByNameForUpdate("omega")).thenReturn(omega);
    AgentReferenceResolver resolver = new AgentReferenceResolver(definitions);

    assertSame(
        target,
        resolver.requireAgentAndSubagentsForUpdate("middle", List.of("omega", "alpha", "middle")));

    InOrder ordered = inOrder(definitions);
    ordered.verify(definitions).getByNameForUpdate("alpha");
    ordered.verify(definitions).getByNameForUpdate("middle");
    ordered.verify(definitions).getByNameForUpdate("omega");
  }
}
