package fun.fengwk.kkstudio.platform.harness.store;

import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;

import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;

public final class EligibilityFixture {
  private EligibilityFixture() {}

  public static SpaceAccess access(JdbcClient client, AgentAccessQuery agents) {
    return access(client, agents, Set.of());
  }

  static SpaceAccess access(JdbcClient client, AgentAccessQuery agents, Set<Long> revoked) {
    var relations = mock(SpaceRelations.class);
    when(relations.grants(anySet()))
        .thenAnswer(
            invocation -> {
              Set<SpaceRelations.GrantKey> keys = invocation.getArgument(0);
              return keys.stream()
                  .filter(key -> !revoked.contains(key.subject()))
                  .collect(Collectors.toSet());
            });

    return new SpaceAccess(
        relations, new StudioUserLock(client), client, new EnvironmentAccessQuery(client), agents);
  }

  static AgentAccessQuery builtinAgents(Long agentOwner) {
    var agents = mock(AgentAccessQuery.class);
    when(agents.activeOwners(anyCollection()))
        .thenAnswer(
            invocation -> {
              Collection<Long> ids = invocation.getArgument(0);
              return ids.stream().collect(Collectors.toMap(id -> id, id -> agentOwner));
            });
    return agents;
  }
}
